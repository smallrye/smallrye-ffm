package io.smallrye.ffm.maven;

import java.lang.classfile.ClassModel;
import java.lang.constant.ClassDesc;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Discovers, caches, and validates all {@code @Struct} and {@code @Union} types across the project
 * and its compile/test classpath, including {@code @ByValue} cycle detection and multi-platform
 * {@code LayoutStrategy.EXTERNAL} YAML rule validation.
 */
final class StructRegistry {
    private final ClassPathIndex index;
    private final ExternalLayouts externalLayouts;
    private final Map<ClassDesc, Optional<StructModel>> cache = new LinkedHashMap<>();

    StructRegistry(ClassPathIndex index, ExternalLayouts externalLayouts) {
        this.index = index;
        this.externalLayouts = externalLayouts;
    }

    /**
     * {@return an empty registry backed by an empty classpath index and empty external layouts}
     */
    static StructRegistry empty() {
        return new StructRegistry(ClassPathIndex.empty(), ExternalLayouts.empty());
    }

    /**
     * Register and inspect a parsed {@link ClassModel} from the current module.
     *
     * @param cm the class model (must not be {@code null})
     * @return the {@link StructModel} if {@code cm} is a {@code @Struct} or {@code @Union}
     */
    Optional<StructModel> register(ClassModel cm) {
        ClassDesc desc = cm.thisClass().asSymbol();
        Optional<StructModel> existing = cache.get(desc);
        if (existing != null) {
            return existing;
        }
        Optional<StructModel> parsed = StructModel.tryParse(cm, index);
        cache.put(desc, parsed);
        if (parsed.isPresent()) {
            resolveDependencies(parsed.get());
        }
        return parsed;
    }

    /**
     * Look up a {@link StructModel} by {@link ClassDesc}, loading from {@link ClassPathIndex} if needed.
     *
     * @param desc the class descriptor (may be {@code null} or non-class)
     * @return the struct/union model, or empty if {@code desc} is not a {@code @Struct}/{@code @Union}
     */
    Optional<StructModel> find(ClassDesc desc) {
        if (desc == null || !desc.isClassOrInterface()) {
            return Optional.empty();
        }
        Optional<StructModel> cached = cache.get(desc);
        if (cached != null) {
            return cached;
        }
        Optional<ClassModel> cmOpt = index.findClass(desc);
        if (cmOpt.isEmpty()) {
            cache.put(desc, Optional.empty());
            return Optional.empty();
        }
        Optional<StructModel> parsed = StructModel.tryParse(cmOpt.get(), index);
        cache.put(desc, parsed);
        if (parsed.isPresent()) {
            resolveDependencies(parsed.get());
        }
        return parsed;
    }

    ExternalLayouts externalLayouts() {
        return externalLayouts;
    }

    private void resolveDependencies(StructModel model) {
        for (StructModel.MemberModel member : model.members()) {
            if (member.leafKind() == StructModel.LeafKind.STRUCT) {
                find(member.leafClass());
            }
        }
    }

    /**
     * Validate all discovered structs/unions and all declared external layout entries:
     * <ul>
     * <li>Reject {@code @ByValue} embedding cycles.</li>
     * <li>Verify {@code LayoutStrategy.NATURAL} vs {@code EXTERNAL} against YAML entries.</li>
     * <li>Verify every external YAML entry maps to a valid {@code @Struct(EXTERNAL)}/{@code @Union(EXTERNAL)}.</li>
     * <li>Verify all YAML platform rules across all matched {@code (OS, CPU)} targets.</li>
     * </ul>
     */
    void validateAll() {
        // 1. Validate every external YAML entry resolves to an @Struct/@Union(EXTERNAL)
        for (String className : externalLayouts.structs().keySet()) {
            ClassDesc desc = ClassDesc.of(className);
            Optional<StructModel> modelOpt = find(desc);
            if (modelOpt.isEmpty()) {
                throw new IllegalArgumentException(
                        "External layout entry references unknown or non-@Struct/@Union class: " + className);
            }
        }

        // Collect snapshot of all discovered models
        List<StructModel> models = new ArrayList<>();
        for (Optional<StructModel> opt : cache.values()) {
            opt.ifPresent(models::add);
        }

        // 2. Cycle detection for @ByValue embeddings
        Map<ClassDesc, VisitState> visitState = new HashMap<>();
        List<ClassDesc> stack = new ArrayList<>();
        for (StructModel model : models) {
            detectCycles(model, visitState, stack);
        }

        // 3. Strategy & external rule validation across all platforms
        for (StructModel model : models) {
            String binaryName = model.binaryName();
            ExternalLayouts.TypeSpec extSpec = externalLayouts.get(binaryName);
            if (model.strategy() == StructModel.Strategy.NATURAL) {
                if (extSpec != null) {
                    throw new IllegalArgumentException(binaryName + " uses LayoutStrategy.NATURAL "
                            + "but also has an external layout definition in layouts.yaml");
                }
            } else {
                if (extSpec == null) {
                    throw new IllegalArgumentException(binaryName + " uses LayoutStrategy.EXTERNAL "
                            + "but has no entry in META-INF/smallrye-ffm/layouts.yaml (or configured layoutsFile)");
                }
                validateExternalType(model, extSpec);
            }
        }
    }

    private void detectCycles(StructModel model, Map<ClassDesc, VisitState> state, List<ClassDesc> stack) {
        ClassDesc desc = model.classDesc();
        VisitState current = state.get(desc);
        if (current == VisitState.VISITED) {
            return;
        }
        if (current == VisitState.VISITING) {
            int idx = stack.indexOf(desc);
            StringBuilder sb = new StringBuilder("Illegal cyclic @ByValue embedding: ");
            for (int i = idx; i < stack.size(); i++) {
                sb.append(ClassPathIndex.binaryName(stack.get(i))).append(" -> ");
            }
            sb.append(ClassPathIndex.binaryName(desc));
            throw new IllegalArgumentException(sb.toString());
        }
        state.put(desc, VisitState.VISITING);
        stack.add(desc);
        for (StructModel.MemberModel member : model.members()) {
            if (member.isByValueStructEmbedding()) {
                StructModel target = find(member.leafClass()).orElseThrow(
                        () -> new IllegalStateException("Missing @Struct/@Union model for " + member.leafClass()));
                detectCycles(target, state, stack);
            }
        }
        stack.removeLast();
        state.put(desc, VisitState.VISITED);
    }

    private void validateExternalType(StructModel model, ExternalLayouts.TypeSpec spec) {
        String binaryName = model.binaryName();
        for (int i = 0; i < spec.rules().size(); i++) {
            ExternalLayouts.PlatformRule rule = spec.rules().get(i);
            String ruleCtx = binaryName + " rule[" + i + "] (" + rule.toConditionString() + ")";
            if (rule.unsupported()) {
                continue;
            }
            for (Map.Entry<String, ExternalLayouts.MemberSpec> entry : rule.members().entrySet()) {
                String memberName = entry.getKey();
                ExternalLayouts.MemberSpec memberSpec = entry.getValue();
                StructModel.MemberModel member = model.member(memberName);
                if (member == null) {
                    throw new IllegalArgumentException(
                            "Unknown member '" + memberName + "' in " + ruleCtx + " (not declared on " + binaryName + ")");
                }
                if (memberSpec.asTypeName() != null) {
                    if (member.isByValueStructEmbedding()) {
                        throw new IllegalArgumentException(
                                "Cannot specify 'as' on @ByValue struct/union member '" + memberName + "' in " + ruleCtx);
                    }
                    model.validateMemberAsOverride(member, memberSpec.asTypeName());
                }
                if (model.kind() == StructModel.Kind.UNION) {
                    if (memberSpec.offset() != null && memberSpec.offset() != 0L) {
                        throw new IllegalArgumentException(
                                "Union member '" + memberName + "' in " + ruleCtx + " must have offset 0 (found "
                                        + memberSpec.offset() + ")");
                    }
                } else if (memberSpec.offset() == null) {
                    throw new IllegalArgumentException(
                            "Struct member '" + memberName + "' in " + ruleCtx + " must specify 'offset'");
                }
            }

            // Validate layout geometry across every concrete (OS, CPU) matched by this rule
            int matchedTargets = 0;
            for (PlatformSpecs.Target target : PlatformSpecs.allTargets()) {
                if (!rule.matches(target)) {
                    continue;
                }
                matchedTargets++;
                validateRuleGeometryForTarget(model, rule, ruleCtx, target);
            }
            if (matchedTargets == 0) {
                throw new IllegalArgumentException(ruleCtx + " matches no supported (OS, CPU) targets");
            }
        }
    }

    private void validateRuleGeometryForTarget(StructModel model, ExternalLayouts.PlatformRule rule,
            String ruleCtx, PlatformSpecs.Target target) {
        List<MemberInterval> intervals = new ArrayList<>();
        long maxEnd = 0L;
        for (Map.Entry<String, ExternalLayouts.MemberSpec> entry : rule.members().entrySet()) {
            String memberName = entry.getKey();
            ExternalLayouts.MemberSpec ms = entry.getValue();
            StructModel.MemberModel member = model.member(memberName);
            long offset = ms.offset() != null ? ms.offset() : 0L;
            PlatformSpecs.SizeAlign sa = memberSizeAlignForTarget(member, ms, target,
                    ruleCtx + "." + memberName + " on " + target);
            long effectiveAlign = ms.align() != null ? ms.align() : sa.align();
            if (offset % effectiveAlign != 0L) {
                throw new IllegalArgumentException(
                        "Member '" + memberName + "' at offset " + offset + " in " + ruleCtx + " on " + target
                                + " is not aligned to " + effectiveAlign + " bytes (specify 'align: 1' or aligned offset)");
            }
            long end = offset + sa.size();
            if (end > maxEnd) {
                maxEnd = end;
            }
            if (model.kind() == StructModel.Kind.STRUCT && sa.size() > 0L) {
                intervals.add(new MemberInterval(memberName, offset, end));
            }
        }
        if (model.kind() == StructModel.Kind.STRUCT) {
            intervals.sort(Comparator.comparingLong(MemberInterval::start).thenComparingLong(MemberInterval::end));
            for (int i = 1; i < intervals.size(); i++) {
                MemberInterval prev = intervals.get(i - 1);
                MemberInterval curr = intervals.get(i);
                if (curr.start() < prev.end()) {
                    throw new IllegalArgumentException(
                            "Overlapping struct members '" + prev.name() + "' [" + prev.start() + ", " + prev.end()
                                    + ") and '" + curr.name() + "' [" + curr.start() + ", " + curr.end()
                                    + ") in " + ruleCtx + " on " + target);
                }
            }
        }
        if (rule.size() != null && rule.size() < maxEnd) {
            throw new IllegalArgumentException(
                    "Explicit size " + rule.size() + " in " + ruleCtx + " on " + target
                            + " is smaller than required member end offset " + maxEnd);
        }
    }

    /**
     * Compute the byte size and natural alignment of a member on {@code target}.
     */
    PlatformSpecs.SizeAlign memberSizeAlignForTarget(StructModel.MemberModel member, ExternalLayouts.MemberSpec ms,
            PlatformSpecs.Target target, String ctx) {
        if (member.kind() == StructModel.MemberKind.ARRAY) {
            if (!member.isInlineArray()) {
                return PlatformSpecs.SizeAlign.of(target.cpu().pointerSizeBytes());
            }
            long count = member.totalInlineElementCount();
            if (member.isInlinePointerArray()) {
                return new PlatformSpecs.SizeAlign(count * target.cpu().pointerSizeBytes(),
                        target.cpu().pointerSizeBytes());
            }
            if (member.leafKind() == StructModel.LeafKind.STRUCT) {
                StructModel nested = find(member.leafClass()).orElseThrow();
                PlatformSpecs.SizeAlign elem = typeSizeAlignForTarget(nested, target, ctx);
                return new PlatformSpecs.SizeAlign(count * elem.size(), elem.align());
            }
            String effectiveAs = ms != null && ms.asTypeName() != null ? ms.asTypeName() : member.asTypeName();
            PlatformSpecs.SizeAlign elem = PlatformSpecs.storageSizeAlign(effectiveAs, target);
            return new PlatformSpecs.SizeAlign(count * elem.size(), elem.align());
        }
        if (member.kind() == StructModel.MemberKind.STRUCT_BY_VALUE) {
            StructModel nested = find(member.leafClass()).orElseThrow();
            return typeSizeAlignForTarget(nested, target, ctx);
        }
        String effectiveAs = ms != null && ms.asTypeName() != null ? ms.asTypeName() : member.asTypeName();
        return PlatformSpecs.storageSizeAlign(effectiveAs, target);
    }

    /**
     * Compute the total byte size and natural alignment of a {@link StructModel} on {@code target}.
     */
    PlatformSpecs.SizeAlign typeSizeAlignForTarget(StructModel model, PlatformSpecs.Target target, String ctx) {
        if (model.strategy() == StructModel.Strategy.EXTERNAL) {
            ExternalLayouts.TypeSpec spec = externalLayouts.get(model.binaryName());
            for (ExternalLayouts.PlatformRule rule : spec.rules()) {
                if (rule.matches(target)) {
                    if (rule.unsupported()) {
                        throw new IllegalArgumentException(
                                ctx + " embeds " + model.binaryName() + " which is unsupported on " + target);
                    }
                    long maxAlign = rule.align() != null ? rule.align() : 1L;
                    long maxEnd = 0L;
                    for (Map.Entry<String, ExternalLayouts.MemberSpec> me : rule.members().entrySet()) {
                        StructModel.MemberModel m = model.member(me.getKey());
                        ExternalLayouts.MemberSpec ms = me.getValue();
                        PlatformSpecs.SizeAlign sa = memberSizeAlignForTarget(m, ms, target, ctx);
                        long mAlign = ms.align() != null ? ms.align() : sa.align();
                        if (mAlign > maxAlign) {
                            maxAlign = mAlign;
                        }
                        long off = ms.offset() != null ? ms.offset() : 0L;
                        long end = off + sa.size();
                        if (end > maxEnd) {
                            maxEnd = end;
                        }
                    }
                    long size = rule.size() != null ? rule.size() : alignUp(maxEnd, maxAlign);
                    return new PlatformSpecs.SizeAlign(size, maxAlign);
                }
            }
            throw new IllegalArgumentException(
                    ctx + " embeds " + model.binaryName() + " which has no matching rule on " + target);
        }

        // NATURAL layout
        long maxAlign = 1L;
        if (model.kind() == StructModel.Kind.UNION) {
            long maxSize = 0L;
            for (StructModel.MemberModel m : model.members()) {
                PlatformSpecs.SizeAlign sa = memberSizeAlignForTarget(m, null, target, ctx);
                if (sa.align() > maxAlign) {
                    maxAlign = sa.align();
                }
                if (sa.size() > maxSize) {
                    maxSize = sa.size();
                }
            }
            return new PlatformSpecs.SizeAlign(alignUp(maxSize, maxAlign), maxAlign);
        } else {
            long offset = 0L;
            for (StructModel.MemberModel m : model.members()) {
                PlatformSpecs.SizeAlign sa = memberSizeAlignForTarget(m, null, target, ctx);
                if (sa.align() > maxAlign) {
                    maxAlign = sa.align();
                }
                offset = alignUp(offset, sa.align()) + sa.size();
            }
            return new PlatformSpecs.SizeAlign(alignUp(offset, maxAlign), maxAlign);
        }
    }

    private static long alignUp(long value, long align) {
        long rem = value % align;
        return rem == 0L ? value : value + (align - rem);
    }

    private enum VisitState {
        VISITING,
        VISITED
    }

    private record MemberInterval(String name, long start, long end) {
    }
}
