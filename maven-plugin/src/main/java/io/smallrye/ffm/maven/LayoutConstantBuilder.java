package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.CD_CallSite;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.NULL;
import static java.lang.constant.ConstantDescs.ofCallsiteBootstrap;
import static java.lang.constant.ConstantDescs.ofConstantBootstrap;

import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.SequenceLayout;
import java.lang.foreign.StructLayout;
import java.lang.foreign.UnionLayout;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds {@link DynamicConstantDesc} descriptors for {@code Bootstraps} layout, offset,
 * and platform-resolution dynamic constants.
 */
final class LayoutConstantBuilder {
    static final ClassDesc CD_Bootstraps = ClassDesc.of("io.smallrye.ffm.Bootstraps");
    static final ClassDesc CD_MemoryLayout = ClassDesc.of(MemoryLayout.class.getName());
    static final ClassDesc CD_StructLayout = ClassDesc.of(StructLayout.class.getName());
    static final ClassDesc CD_UnionLayout = ClassDesc.of(UnionLayout.class.getName());
    static final ClassDesc CD_SequenceLayout = ClassDesc.of(SequenceLayout.class.getName());
    static final ClassDesc CD_ValueLayout = ClassDesc.of(ValueLayout.class.getName());

    static final DirectMethodHandleDesc BSM_NATURAL_STRUCT_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "naturalStructLayout", CD_StructLayout, CD_MemoryLayout.arrayType());
    static final DirectMethodHandleDesc BSM_NATURAL_UNION_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "naturalUnionLayout", CD_UnionLayout, CD_MemoryLayout.arrayType());
    static final DirectMethodHandleDesc BSM_EXTERNAL_STRUCT_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "externalStructLayout", CD_StructLayout, CD_long, CD_long, CD_Object.arrayType());
    static final DirectMethodHandleDesc BSM_EXTERNAL_UNION_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "externalUnionLayout", CD_UnionLayout, CD_long, CD_long, CD_MemoryLayout.arrayType());
    static final DirectMethodHandleDesc BSM_PLATFORM_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "platformLayout", CD_MemoryLayout, CD_Object.arrayType());
    static final DirectMethodHandleDesc BSM_PLATFORM_STRING = ofConstantBootstrap(
            CD_Bootstraps, "platformString", CD_String, CD_Object.arrayType());
    static final DirectMethodHandleDesc BSM_STORAGE_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "storageLayout", CD_ValueLayout, CD_String);
    static final DirectMethodHandleDesc BSM_STORAGE_LAYOUT_ALIGNED = ofConstantBootstrap(
            CD_Bootstraps, "storageLayout", CD_ValueLayout, CD_String, CD_long);
    static final DirectMethodHandleDesc BSM_SEQUENCE_LAYOUT = ofConstantBootstrap(
            CD_Bootstraps, "sequenceLayout", CD_SequenceLayout, CD_long, CD_MemoryLayout);
    static final DirectMethodHandleDesc BSM_FIELD_OFFSET = ofConstantBootstrap(
            CD_Bootstraps, "fieldOffset", CD_long, CD_MemoryLayout);

    static final DirectMethodHandleDesc BSM_STRUCT_GET = ofCallsiteBootstrap(
            CD_Bootstraps, "structGet", CD_CallSite, CD_MemoryLayout, CD_String);
    static final DirectMethodHandleDesc BSM_STRUCT_SET = ofCallsiteBootstrap(
            CD_Bootstraps, "structSet", CD_CallSite, CD_MemoryLayout, CD_String);
    static final DirectMethodHandleDesc BSM_ARRAY_GET = ofCallsiteBootstrap(
            CD_Bootstraps, "arrayGet", CD_CallSite);
    static final DirectMethodHandleDesc BSM_ARRAY_SET = ofCallsiteBootstrap(
            CD_Bootstraps, "arraySet", CD_CallSite);

    private final StructRegistry registry;
    private final Map<ClassDesc, DynamicConstantDesc<? extends MemoryLayout>> layoutCache = new HashMap<>();

    LayoutConstantBuilder(StructRegistry registry) {
        this.registry = registry;
    }

    /**
     * {@return the {@code condy} descriptor for the given struct or union's group layout (may evaluate to {@code null}
     * on unsupported platforms)}
     *
     * @param model the struct or union model (must not be {@code null})
     */
    DynamicConstantDesc<? extends MemoryLayout> layoutDesc(StructModel model) {
        return layoutCache.computeIfAbsent(model.classDesc(), ignored -> buildGroupLayout(model, "_"));
    }

    /**
     * {@return the {@code condy} descriptor for a member's byte offset within {@code model}}
     *
     * @param model the enclosing struct or union model
     * @param fieldName the member name
     */
    DynamicConstantDesc<Long> fieldOffsetDesc(StructModel model, String fieldName) {
        return DynamicConstantDesc.ofNamed(BSM_FIELD_OFFSET, fieldName, CD_long, layoutDesc(model));
    }

    /**
     * {@return a {@code ConstantDesc} yielding the effective {@code AsType} name for {@code member} on the runtime
     * platform (either a plain {@link String} or a {@code platformString} {@code condy})}
     *
     * @param model the enclosing struct or union model
     * @param member the member model
     */
    ConstantDesc memberAsTypeDesc(StructModel model, StructModel.MemberModel member) {
        if (model.strategy() == StructModel.Strategy.NATURAL) {
            return member.asTypeName();
        }
        ExternalLayouts.TypeSpec spec = registry.externalLayouts().get(model.binaryName());
        Set<String> distinct = new LinkedHashSet<>();
        List<ConstantDesc> args = new ArrayList<>();
        for (ExternalLayouts.PlatformRule rule : spec.rules()) {
            if (rule.unsupported()) {
                continue;
            }
            ExternalLayouts.MemberSpec ms = rule.members().get(member.name());
            if (ms == null) {
                continue;
            }
            String effective = ms.asTypeName() != null ? ms.asTypeName() : member.asTypeName();
            distinct.add(effective);
            args.add(rule.toConditionString());
            args.add(effective);
        }
        if (distinct.isEmpty()) {
            return member.asTypeName();
        }
        if (distinct.size() == 1) {
            return distinct.iterator().next();
        }
        return DynamicConstantDesc.ofNamed(BSM_PLATFORM_STRING, "_", CD_String, args.toArray(ConstantDesc[]::new));
    }

    /**
     * {@return the {@code condy} descriptor for a storage {@link ValueLayout}}
     *
     * @param name layout name or {@code "_"}
     * @param asTypeName the {@code AsType} constant name
     */
    static DynamicConstantDesc<ValueLayout> storageLayoutDesc(String name, String asTypeName) {
        return DynamicConstantDesc.ofNamed(BSM_STORAGE_LAYOUT, name, CD_ValueLayout, asTypeName);
    }

    /**
     * {@return the {@code condy} descriptor for a storage {@link ValueLayout} with an optional alignment override}
     *
     * @param name layout name or {@code "_"}
     * @param asTypeName the {@code AsType} constant name
     * @param alignment explicit alignment override, or {@code null} for natural alignment
     */
    static DynamicConstantDesc<ValueLayout> storageLayoutDesc(String name, String asTypeName, Long alignment) {
        if (alignment == null) {
            return storageLayoutDesc(name, asTypeName);
        }
        return DynamicConstantDesc.ofNamed(BSM_STORAGE_LAYOUT_ALIGNED, name, CD_ValueLayout, asTypeName, alignment);
    }

    /**
     * {@return the {@code condy} descriptor for a leaf element layout of an array or struct pointer}
     *
     * @param leafKind leaf element kind
     * @param leafClass leaf class descriptor
     * @param asTypeName leaf {@code AsType} name (for primitive/enum/pointer)
     */
    ConstantDesc leafLayoutDesc(StructModel.LeafKind leafKind, ClassDesc leafClass, String asTypeName) {
        if (leafKind == StructModel.LeafKind.STRUCT) {
            StructModel nested = registry.find(leafClass).orElseThrow();
            return layoutDesc(nested);
        }
        return storageLayoutDesc("_", asTypeName);
    }

    private DynamicConstantDesc<? extends MemoryLayout> buildGroupLayout(StructModel model, String layoutName) {
        ClassDesc targetLayoutType = model.kind() == StructModel.Kind.STRUCT ? CD_StructLayout : CD_UnionLayout;
        if (model.strategy() == StructModel.Strategy.NATURAL) {
            DirectMethodHandleDesc bsm = model.kind() == StructModel.Kind.STRUCT
                    ? BSM_NATURAL_STRUCT_LAYOUT
                    : BSM_NATURAL_UNION_LAYOUT;
            ConstantDesc[] args = new ConstantDesc[model.members().size()];
            for (int i = 0; i < model.members().size(); i++) {
                args[i] = buildMemberLayout(model.members().get(i), null);
            }
            return DynamicConstantDesc.ofNamed(bsm, layoutName, targetLayoutType, args);
        }

        ExternalLayouts.TypeSpec spec = registry.externalLayouts().get(model.binaryName());
        List<ConstantDesc> rulePairs = new ArrayList<>(spec.rules().size() * 2);
        for (ExternalLayouts.PlatformRule rule : spec.rules()) {
            rulePairs.add(rule.toConditionString());
            if (rule.unsupported()) {
                rulePairs.add(NULL);
            } else {
                rulePairs.add(buildExternalRuleLayout(model, rule, targetLayoutType));
            }
        }
        return DynamicConstantDesc.ofNamed(BSM_PLATFORM_LAYOUT, layoutName, targetLayoutType,
                rulePairs.toArray(ConstantDesc[]::new));
    }

    private ConstantDesc buildExternalRuleLayout(StructModel model, ExternalLayouts.PlatformRule rule,
            ClassDesc targetLayoutType) {
        long explicitSize = rule.size() != null ? rule.size() : -1L;
        long explicitAlign = rule.align() != null ? rule.align() : -1L;
        if (model.kind() == StructModel.Kind.UNION) {
            List<ConstantDesc> memberDescs = new ArrayList<>(rule.members().size());
            for (Map.Entry<String, ExternalLayouts.MemberSpec> entry : rule.members().entrySet()) {
                StructModel.MemberModel m = model.member(entry.getKey());
                memberDescs.add(buildMemberLayout(m, entry.getValue()));
            }
            List<ConstantDesc> args = new ArrayList<>(2 + memberDescs.size());
            args.add(explicitSize);
            args.add(explicitAlign);
            args.addAll(memberDescs);
            return DynamicConstantDesc.ofNamed(BSM_EXTERNAL_UNION_LAYOUT, "_", targetLayoutType,
                    args.toArray(ConstantDesc[]::new));
        }

        List<Map.Entry<String, ExternalLayouts.MemberSpec>> sorted = new ArrayList<>(rule.members().entrySet());
        sorted.sort(Comparator.comparingLong(e -> e.getValue().offset()));
        List<ConstantDesc> args = new ArrayList<>(2 + sorted.size() * 2);
        args.add(explicitSize);
        args.add(explicitAlign);
        for (Map.Entry<String, ExternalLayouts.MemberSpec> entry : sorted) {
            StructModel.MemberModel m = model.member(entry.getKey());
            args.add(entry.getValue().offset());
            args.add(buildMemberLayout(m, entry.getValue()));
        }
        return DynamicConstantDesc.ofNamed(BSM_EXTERNAL_STRUCT_LAYOUT, "_", targetLayoutType,
                args.toArray(ConstantDesc[]::new));
    }

    private ConstantDesc buildMemberLayout(StructModel.MemberModel member, ExternalLayouts.MemberSpec ms) {
        String name = member.name();
        Long align = ms != null ? ms.align() : null;
        if (member.kind() == StructModel.MemberKind.STRUCT_BY_VALUE) {
            StructModel nested = registry.find(member.leafClass()).orElseThrow();
            return buildGroupLayout(nested, name);
        }
        if (member.kind() == StructModel.MemberKind.ARRAY) {
            if (!member.isInlineArray()) {
                return storageLayoutDesc(name, "ptr", align);
            }
            ConstantDesc elem;
            if (member.isInlinePointerArray()) {
                elem = storageLayoutDesc("_", "ptr", align);
            } else if (member.leafKind() == StructModel.LeafKind.STRUCT) {
                StructModel nested = registry.find(member.leafClass()).orElseThrow();
                elem = buildGroupLayout(nested, "_");
            } else {
                String effAs = ms != null && ms.asTypeName() != null ? ms.asTypeName() : member.asTypeName();
                elem = storageLayoutDesc("_", effAs, align);
            }
            int lastInline = -1;
            for (int d = 0; d < member.arrayRank(); d++) {
                if (member.inlineLengths()[d] > 0) {
                    lastInline = d;
                }
            }
            ConstantDesc cur = elem;
            for (int d = lastInline; d >= 0; d--) {
                String seqName = d == 0 ? name : "_";
                cur = DynamicConstantDesc.ofNamed(BSM_SEQUENCE_LAYOUT, seqName, CD_SequenceLayout,
                        Long.valueOf(member.inlineLengths()[d]), cur);
            }
            return cur;
        }
        String effAs = ms != null && ms.asTypeName() != null ? ms.asTypeName() : member.asTypeName();
        return storageLayoutDesc(name, effAs, align);
    }
}
