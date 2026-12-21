package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.CD_void;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.instruction.ArrayLoadInstruction;
import java.lang.classfile.instruction.ArrayStoreInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.smallrye.simple_ir.BasicBlock;
import io.smallrye.simple_ir.BlockRef;
import io.smallrye.simple_ir.ControlFlowGraph;
import io.smallrye.simple_ir.DynamicLocalSlot;
import io.smallrye.simple_ir.ExceptionHandlerEntry;
import io.smallrye.simple_ir.LocalSlot;
import io.smallrye.simple_ir.Location;
import io.smallrye.simple_ir.MethodBody;
import io.smallrye.simple_ir.SimpleIR;
import io.smallrye.simple_ir.StackSlot;
import io.smallrye.simple_ir.node.ArrayLengthInstructionNode;
import io.smallrye.simple_ir.node.ArrayLoadInstructionNode;
import io.smallrye.simple_ir.node.ArrayStoreInstructionNode;
import io.smallrye.simple_ir.node.BranchInstructionNode;
import io.smallrye.simple_ir.node.ConstantInstructionNode;
import io.smallrye.simple_ir.node.ConstantNode;
import io.smallrye.simple_ir.node.ConvertInstructionNode;
import io.smallrye.simple_ir.node.FieldInstructionNode;
import io.smallrye.simple_ir.node.GotoInstructionNode;
import io.smallrye.simple_ir.node.InitializedNode;
import io.smallrye.simple_ir.node.InstructionNode;
import io.smallrye.simple_ir.node.InvokeDynamicInstructionNode;
import io.smallrye.simple_ir.node.InvokeInstructionNode;
import io.smallrye.simple_ir.node.LoadInstructionNode;
import io.smallrye.simple_ir.node.LocalSlotNode;
import io.smallrye.simple_ir.node.LookupSwitchInstructionNode;
import io.smallrye.simple_ir.node.NewArrayInstructionNode;
import io.smallrye.simple_ir.node.NewMultiArrayInstructionNode;
import io.smallrye.simple_ir.node.NewObjectInstructionNode;
import io.smallrye.simple_ir.node.Node;
import io.smallrye.simple_ir.node.ReturnInstructionNode;
import io.smallrye.simple_ir.node.StackSlotNode;
import io.smallrye.simple_ir.node.StoreInstructionNode;
import io.smallrye.simple_ir.node.SwitchCase;
import io.smallrye.simple_ir.node.SwitchInstructionNode;
import io.smallrye.simple_ir.node.TableSwitchInstructionNode;
import io.smallrye.simple_ir.node.TypeCheckInstructionNode;
import io.smallrye.simple_ir.type.JavaType;

/**
 * Performs intra-method provenance analysis and {@code SimpleIR} bytecode lowering for {@code @Struct},
 * {@code @Union}, native arrays, and {@code FFM.*} intrinsics.
 */
final class StructLowering {
    static final ClassDesc CD_FFM = ClassDesc.of("io.smallrye.ffm.FFM");
    static final ClassDesc CD_Arena = ClassDesc.of(Arena.class.getName());
    static final ClassDesc CD_MemorySegment = ClassDesc.of(MemorySegment.class.getName());
    static final ClassDesc CD_SegmentAllocator = ClassDesc.of(SegmentAllocator.class.getName());
    static final ClassDesc CD_MemoryLayout = ClassDesc.of(MemoryLayout.class.getName());
    private static final ClassDesc CD_Link = ClassDesc.of("io.smallrye.ffm.Link");
    private static final ClassDesc CD_Dispatch = ClassDesc.of("io.smallrye.ffm.Dispatch");

    private static final Map<String, String> PRIMITIVE_ALLOCATOR_AS_TYPES = Map.of(
            "allocateBooleans", "stdc_bool",
            "allocateBytes", "s8",
            "allocateShorts", "s16",
            "allocateChars", "u16",
            "allocateInts", "s32",
            "allocateLongs", "s64",
            "allocateFloats", "f32",
            "allocateDoubles", "f64",
            "allocateSegments", "ptr");

    private static final Map<String, ClassDesc> PRIMITIVE_ALLOCATOR_LEAF = Map.of(
            "allocateBooleans", ClassDesc.ofDescriptor("Z"),
            "allocateBytes", ClassDesc.ofDescriptor("B"),
            "allocateShorts", ClassDesc.ofDescriptor("S"),
            "allocateChars", ClassDesc.ofDescriptor("C"),
            "allocateInts", ClassDesc.ofDescriptor("I"),
            "allocateLongs", ClassDesc.ofDescriptor("J"),
            "allocateFloats", ClassDesc.ofDescriptor("F"),
            "allocateDoubles", ClassDesc.ofDescriptor("D"),
            "allocateSegments", CD_MemorySegment);

    private StructLowering() {
    }

    /**
     * Validate and, if applicable, lower a method body that touches {@code @Struct}, {@code @Union},
     * native arrays, or {@code FFM.*} intrinsics.
     *
     * @param mm the method model (must not be {@code null})
     * @param ownerBinaryName enclosing class binary name for diagnostics (must not be {@code null})
     * @param zb the class builder to emit the transformed method into (must not be {@code null})
     * @param ir the {@code SimpleIR} session configured with the project {@link ClassPathIndex}
     * @param registry the validated struct/union registry
     * @param index the classpath index
     * @return {@code true} if the method was transformed and written to {@code zb}, or {@code false} if untouched
     */
    static boolean processMethod(MethodModel mm, String ownerBinaryName, ClassBuilder zb, SimpleIR ir,
            StructRegistry registry, ClassPathIndex index) {
        if ("io.smallrye.ffm.FFM".equals(ownerBinaryName)) {
            return false;
        }
        String methodCtx = ownerBinaryName + "." + mm.methodName().stringValue()
                + mm.methodTypeSymbol().descriptorString();
        if (!mm.flags().has(AccessFlag.NATIVE) && !hasLinkOrDispatchAnnotation(mm)) {
            validateNonNativeSignature(mm.methodTypeSymbol(), methodCtx, registry);
        }
        if (mm.code().isEmpty()) {
            return false;
        }
        CodeModel cm = mm.code().get();
        if (!preScanTouchesFfmOrStructs(cm, registry)) {
            return false;
        }

        MethodBody body = ir.read(cm);
        AnalysisResult analysis = analyze(body, methodCtx, ir, registry, index);
        if (!analysis.needsTransform()) {
            return false;
        }
        lower(body, methodCtx, ir, registry, index, analysis);

        zb.withMethod(mm.methodName(), mm.methodType(), mm.flags().flagsMask(), mb -> {
            for (MethodElement me : mm.elementList()) {
                if (me instanceof CodeAttribute) {
                    mb.withCode(cb -> ir.write(body, cb));
                } else {
                    mb.with(me);
                }
            }
        });
        return true;
    }

    private static void validateNonNativeSignature(MethodTypeDesc desc, String methodCtx, StructRegistry registry) {
        if (isStructOrStructArray(desc.returnType(), registry)) {
            throw new IllegalArgumentException(
                    "@Struct/@Union types are not allowed in non-@Link/@Dispatch method signatures: " + methodCtx);
        }
        for (ClassDesc param : desc.parameterList()) {
            if (isStructOrStructArray(param, registry)) {
                throw new IllegalArgumentException(
                        "@Struct/@Union types are not allowed in non-@Link/@Dispatch method signatures: " + methodCtx);
            }
        }
    }

    private static boolean hasLinkOrDispatchAnnotation(MethodModel mm) {
        Optional<RuntimeInvisibleAnnotationsAttribute> ria = mm.findAttribute(Attributes.runtimeInvisibleAnnotations());
        if (ria.isEmpty()) {
            return false;
        }
        for (Annotation ann : ria.get().annotations()) {
            ClassDesc ad = ClassDesc.ofDescriptor(ann.className().stringValue());
            if (CD_Link.equals(ad) || CD_Dispatch.equals(ad)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasStructSignature(MethodTypeDesc desc, StructRegistry registry) {
        if (isStructOrStructArray(desc.returnType(), registry)) {
            return true;
        }
        for (ClassDesc param : desc.parameterList()) {
            if (isStructOrStructArray(param, registry)) {
                return true;
            }
        }
        return false;
    }

    private static MethodTypeDesc eraseStructMethodType(MethodTypeDesc desc, StructRegistry registry) {
        ClassDesc ret = eraseStructClassDesc(desc.returnType(), registry);
        List<ClassDesc> params = new ArrayList<>(desc.parameterCount());
        boolean changed = !ret.equals(desc.returnType());
        for (int i = 0; i < desc.parameterCount(); i++) {
            ClassDesc p = desc.parameterType(i);
            ClassDesc ep = eraseStructClassDesc(p, registry);
            if (!ep.equals(p)) {
                changed = true;
            }
            params.add(ep);
        }
        return changed ? MethodTypeDesc.of(ret, params) : desc;
    }

    private static ClassDesc eraseStructClassDesc(ClassDesc desc, StructRegistry registry) {
        ClassDesc leaf = leafComponent(desc);
        if (leaf.isClassOrInterface() && registry.find(leaf).isPresent()) {
            int rank = arrayRank(desc);
            return rank == 0 ? CD_MemorySegment : CD_MemorySegment.arrayType(rank);
        }
        return desc;
    }

    private static boolean isStructOrStructArray(ClassDesc desc, StructRegistry registry) {
        ClassDesc leaf = leafComponent(desc);
        return leaf.isClassOrInterface() && registry.find(leaf).isPresent();
    }

    private static boolean preScanTouchesFfmOrStructs(CodeModel cm, StructRegistry registry) {
        for (CodeElement ce : cm) {
            switch (ce) {
                case InvokeInstruction ii -> {
                    ClassDesc owner = ii.owner().asSymbol();
                    if (CD_FFM.equals(owner) || isStructOrStructArray(owner, registry)) {
                        return true;
                    }
                    MethodTypeDesc mt = ii.typeSymbol();
                    if (isStructOrStructArray(mt.returnType(), registry)) {
                        return true;
                    }
                    for (ClassDesc p : mt.parameterList()) {
                        if (isStructOrStructArray(p, registry)) {
                            return true;
                        }
                    }
                }
                case FieldInstruction fi -> {
                    if (registry.find(fi.owner().asSymbol()).isPresent()
                            || isStructOrStructArray(fi.typeSymbol(), registry)) {
                        return true;
                    }
                }
                case NewObjectInstruction noi -> {
                    if (registry.find(noi.className().asSymbol()).isPresent()) {
                        return true;
                    }
                }
                case TypeCheckInstruction tci -> {
                    if (isStructOrStructArray(tci.type().asSymbol(), registry)) {
                        return true;
                    }
                }
                case NewReferenceArrayInstruction nra -> {
                    if (isStructOrStructArray(nra.componentType().asSymbol(), registry)) {
                        return true;
                    }
                }
                case NewMultiArrayInstruction nma -> {
                    if (isStructOrStructArray(nma.arrayType().asSymbol(), registry)) {
                        return true;
                    }
                }
                case ArrayLoadInstruction ali -> {
                    // Handled via source array provenance
                }
                case ArrayStoreInstruction asi -> {
                    // Handled via target array provenance
                }
                default -> {
                }
            }
        }
        return false;
    }

    // =========================================================================
    // Phase 4a: Forward CFG Provenance Analysis
    // =========================================================================

    private static AnalysisResult analyze(MethodBody body, String methodCtx, SimpleIR ir,
            StructRegistry registry, ClassPathIndex index) {
        ControlFlowGraph cfg = ControlFlowGraph.compute(body);
        List<BasicBlock> rpo = cfg.reversePostOrder();
        Map<BlockRef, BasicBlock> blockByRef = new IdentityHashMap<>();
        for (BasicBlock b : body.basicBlocks()) {
            blockByRef.put(b.ref(), b);
        }

        // Pre-index inferred target JavaTypes for FFM.allocate/FFM.as wrapped in CHECKCAST -> StoreInstructionNode
        Map<TypeCheckInstructionNode, JavaType> castSlotTypes = collectCastStoreTargetTypes(body);
        Set<InvokeInstructionNode> wrappedFfmCalls = collectWrappedFfmCalls(body);

        Map<BlockRef, Map<LocalSlot, Provenance>> blockInLocals = new IdentityHashMap<>();
        Map<BlockRef, Map<LocalSlot, Provenance>> blockOutLocals = new IdentityHashMap<>();
        Map<BlockRef, Map<StackSlot, Provenance>> blockInStacks = new IdentityHashMap<>();
        Map<BlockRef, Map<BlockRef, Map<StackSlot, Provenance>>> blockOutEdgeStacks = new IdentityHashMap<>();
        Map<BlockRef, Map<Node, Provenance>> blockNodeProvs = new IdentityHashMap<>();

        // Seed entry block parameters
        if (!rpo.isEmpty()) {
            Map<LocalSlot, Provenance> entryLocals = new LinkedHashMap<>();
            if (body.thisSlot() != null) {
                entryLocals.put(body.thisSlot(), Provenance.PLAIN);
            }
            for (LocalSlot paramSlot : body.parameterSlots()) {
                entryLocals.put(paramSlot, initialProvenanceForType(paramSlot.type(), registry));
            }
            blockInLocals.put(rpo.getFirst().ref(), entryLocals);
            blockInStacks.put(rpo.getFirst().ref(), Map.of());
        }

        // Fixed-point loop
        boolean changed = true;
        int maxIterations = Math.max(16, rpo.size() * 8);
        int iter = 0;
        while (changed) {
            if (++iter > maxIterations) {
                throw new IllegalStateException("Provenance analysis did not converge in " + methodCtx);
            }
            changed = false;
            for (BasicBlock block : rpo) {
                BlockRef ref = block.ref();
                List<BasicBlock> preds = cfg.predecessorsOf(block);

                Map<LocalSlot, Provenance> inLocals = new LinkedHashMap<>();
                if (block == rpo.getFirst() && blockInLocals.containsKey(ref)) {
                    inLocals.putAll(blockInLocals.get(ref));
                }
                for (BasicBlock pred : preds) {
                    Map<LocalSlot, Provenance> predOut = blockOutLocals.get(pred.ref());
                    if (predOut == null) {
                        continue;
                    }
                    for (Map.Entry<LocalSlot, Provenance> e : predOut.entrySet()) {
                        inLocals.merge(e.getKey(), e.getValue(), Provenance::join);
                    }
                }

                Map<StackSlot, Provenance> inStacks = new LinkedHashMap<>();
                if (!block.stackSlots().isEmpty()) {
                    for (BasicBlock pred : preds) {
                        Map<BlockRef, Map<StackSlot, Provenance>> predEdges = blockOutEdgeStacks.get(pred.ref());
                        if (predEdges == null) {
                            continue;
                        }
                        Map<StackSlot, Provenance> edgeMap = predEdges.get(ref);
                        if (edgeMap == null) {
                            continue;
                        }
                        for (Map.Entry<StackSlot, Provenance> e : edgeMap.entrySet()) {
                            inStacks.merge(e.getKey(), e.getValue(), Provenance::join);
                        }
                    }
                    // Exception handler entries receive the caught Throwable (PLAIN) in stack slot 0
                    for (StackSlot ss : block.stackSlots().keySet()) {
                        inStacks.putIfAbsent(ss, Provenance.PLAIN);
                    }
                }

                blockInLocals.put(ref, Map.copyOf(inLocals));
                blockInStacks.put(ref, Map.copyOf(inStacks));

                Map<LocalSlot, Provenance> curLocals = new LinkedHashMap<>(inLocals);
                Map<Node, Provenance> nodeProvs = new IdentityHashMap<>();
                for (Map.Entry<StackSlot, StackSlotNode> sse : block.stackSlots().entrySet()) {
                    Provenance sp = inStacks.getOrDefault(sse.getKey(), Provenance.PLAIN);
                    nodeProvs.put(sse.getValue(), sp);
                }

                Map<BlockRef, Map<StackSlot, Provenance>> outEdges = simulateBlock(
                        block, body, curLocals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        false);

                blockNodeProvs.put(ref, nodeProvs);
                Map<LocalSlot, Provenance> prevOut = blockOutLocals.put(ref, Map.copyOf(curLocals));
                Map<BlockRef, Map<StackSlot, Provenance>> prevEdges = blockOutEdgeStacks.put(ref, outEdges);
                if (!curLocals.equals(prevOut) || !edgeMapsEqual(outEdges, prevEdges)) {
                    changed = true;
                }
            }
        }

        // Final verification pass: fail on any CONFLICT reads/writes/escapes, unsupported instructions, etc.
        boolean needsTransform = false;
        Map<LocalSlot, SlotReplacements> slotTargets = new IdentityHashMap<>();
        for (BasicBlock block : rpo) {
            BlockRef ref = block.ref();
            Map<LocalSlot, Provenance> curLocals = new LinkedHashMap<>(blockInLocals.getOrDefault(ref, Map.of()));
            Map<Node, Provenance> nodeProvs = new IdentityHashMap<>();
            for (Map.Entry<StackSlot, StackSlotNode> sse : block.stackSlots().entrySet()) {
                Provenance sp = blockInStacks.getOrDefault(ref, Map.of()).getOrDefault(sse.getKey(), Provenance.PLAIN);
                if (sp instanceof Provenance.Conflict c) {
                    throw new IllegalArgumentException(c.reason() + " in " + methodCtx);
                }
                nodeProvs.put(sse.getValue(), sp);
                if (requiresSlotErasure(sp)) {
                    needsTransform = true;
                }
            }
            simulateBlock(block, body, curLocals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, true);
            for (Provenance p : nodeProvs.values()) {
                if (requiresTransform(p)) {
                    needsTransform = true;
                    break;
                }
            }
            for (InstructionNode ins : block.instructions()) {
                if (ins instanceof InvokeInstructionNode ii && CD_FFM.equals(ii.owner())) {
                    needsTransform = true;
                } else if (ins instanceof FieldInstructionNode fi && registry.find(fi.owner()).isPresent()) {
                    needsTransform = true;
                } else if (ins instanceof NewArrayInstructionNode na
                        && isStructOrStructArray(na.arrayType().classDesc(), registry)) {
                    needsTransform = true;
                } else if (ins instanceof NewMultiArrayInstructionNode nma
                        && isStructOrStructArray(nma.arrayDesc(), registry)) {
                    needsTransform = true;
                } else if (ins instanceof InvokeInstructionNode ii
                        && hasStructSignature(ii.methodType().toMethodTypeDesc(), registry)) {
                    needsTransform = true;
                }
            }
        }
        for (BasicBlock block : rpo) {
            Map<Node, Provenance> nodeProvs = blockNodeProvs.get(block.ref());
            for (InstructionNode ins : block.instructions()) {
                if (ins instanceof LoadInstructionNode li) {
                    Provenance lp = nodeProvs.get(li);
                    recordSlotUse(slotTargets, li.slot(), lp, registry, methodCtx);
                } else if (ins instanceof StoreInstructionNode si) {
                    Provenance sp = nodeProvs.get(si.valueNode());
                    recordSlotUse(slotTargets, si.slot(), sp, registry, methodCtx);
                }
            }
        }

        return new AnalysisResult(needsTransform, blockInStacks, blockNodeProvs, castSlotTypes, slotTargets);
    }

    private static Map<TypeCheckInstructionNode, JavaType> collectCastStoreTargetTypes(MethodBody body) {
        Map<TypeCheckInstructionNode, JavaType> map = new IdentityHashMap<>();
        for (BasicBlock block : body.basicBlocks()) {
            for (InstructionNode ins : block.instructions()) {
                if (ins instanceof StoreInstructionNode si && si.valueNode() instanceof TypeCheckInstructionNode tc
                        && tc.isCheckCast()) {
                    map.putIfAbsent(tc, si.slot().type());
                }
            }
        }
        return map;
    }

    private static Set<InvokeInstructionNode> collectWrappedFfmCalls(MethodBody body) {
        Set<InvokeInstructionNode> wrapped = Collections.newSetFromMap(new IdentityHashMap<>());
        for (BasicBlock block : body.basicBlocks()) {
            for (InstructionNode ins : block.instructions()) {
                if (ins instanceof TypeCheckInstructionNode tc && tc.isCheckCast()
                        && tc.targetNode() instanceof InvokeInstructionNode ii
                        && CD_FFM.equals(ii.owner())
                        && ("allocate".equals(ii.name()) || "as".equals(ii.name()))) {
                    wrapped.add(ii);
                }
            }
        }
        return wrapped;
    }

    private static boolean edgeMapsEqual(Map<BlockRef, Map<StackSlot, Provenance>> a,
            Map<BlockRef, Map<StackSlot, Provenance>> b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<BlockRef, Map<StackSlot, Provenance>> e : a.entrySet()) {
            Map<StackSlot, Provenance> other = b.get(e.getKey());
            if (!e.getValue().equals(other)) {
                return false;
            }
        }
        return true;
    }

    private static Map<BlockRef, Map<StackSlot, Provenance>> simulateBlock(
            BasicBlock block,
            MethodBody body,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {

        Map<BlockRef, Map<StackSlot, Provenance>> outEdges = new IdentityHashMap<>();
        for (InstructionNode ins : block.instructions()) {
            evalNode(ins, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify);
            switch (ins) {
                case StoreInstructionNode si -> {
                    Provenance vp = evalNode(si.valueNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                            registry, index, strictVerify);
                    locals.put(si.slot(), vp);
                }
                case GotoInstructionNode gi -> outEdges.put(gi.targetBlock(), evalStackArgs(gi.targetArgs(),
                        locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify));
                case BranchInstructionNode bi -> {
                    outEdges.put(bi.targetBlock(), evalStackArgs(bi.targetArgs(),
                            locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify));
                    if (bi.elseBlock() != null) {
                        outEdges.put(bi.elseBlock(), evalStackArgs(bi.elseArgs(),
                                locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                                strictVerify));
                    }
                }
                case SwitchInstructionNode sw -> {
                    outEdges.put(sw.defaultBlock(), evalStackArgs(sw.defaultArgs(),
                            locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify));
                    for (SwitchCase sc : sw.cases()) {
                        outEdges.put(sc.targetBlock(), evalStackArgs(sc.targetArgs(),
                                locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                                strictVerify));
                    }
                }
                default -> {
                }
            }
        }

        // Fallthrough edges (if terminator is null or non-branching/non-returning)
        InstructionNode term = block.terminator();
        boolean hasFallthrough = term == null || !(term instanceof GotoInstructionNode
                || term instanceof BranchInstructionNode
                || term instanceof SwitchInstructionNode
                || term instanceof ReturnInstructionNode
                || term instanceof io.smallrye.simple_ir.node.ThrowInstructionNode);
        if (hasFallthrough) {
            List<BasicBlock> allBlocks = body.basicBlocks();
            int idx = allBlocks.indexOf(block);
            if (idx >= 0 && idx + 1 < allBlocks.size()) {
                BasicBlock next = allBlocks.get(idx + 1);
                if (!next.stackSlots().isEmpty()) {
                    // Find unconsumed value-producing nodes at tail of block matching next.stackSlots().size()
                    List<Node> candidates = collectFallthroughCandidates(block, next.stackSlots().size());
                    Map<StackSlot, Provenance> edge = new LinkedHashMap<>();
                    int n = Math.min(candidates.size(), next.stackSlots().size());
                    for (int i = 0; i < n; i++) {
                        edge.put(StackSlot.of(i), evalNode(candidates.get(i), locals, nodeProvs, castSlotTypes,
                                wrappedFfmCalls, methodCtx, registry, index, strictVerify));
                    }
                    outEdges.put(next.ref(), Map.copyOf(edge));
                }
            }
        }
        return outEdges;
    }

    private static List<Node> collectFallthroughCandidates(BasicBlock block, int needed) {
        Set<Node> used = Collections.newSetFromMap(new IdentityHashMap<>());
        for (InstructionNode ins : block.instructions()) {
            markOperandsUsed(ins, used);
        }
        List<Node> unconsumed = new ArrayList<>();
        for (StackSlotNode ssn : block.stackSlots().values()) {
            if (!used.contains(ssn)) {
                unconsumed.add(ssn);
            }
        }
        for (InstructionNode ins : block.instructions()) {
            if (!ins.isVoid() && !used.contains(ins)) {
                unconsumed.add(ins);
            }
        }
        int start = Math.max(0, unconsumed.size() - needed);
        return unconsumed.subList(start, unconsumed.size());
    }

    private static void markOperandsUsed(InstructionNode ins, Set<Node> used) {
        switch (ins) {
            case StoreInstructionNode si -> used.add(si.valueNode());
            case ArrayStoreInstructionNode as -> {
                used.add(as.arrayNode());
                used.add(as.indexNode());
                used.add(as.valueNode());
            }
            case FieldInstructionNode fi -> {
                if (fi.receiverNode() != null) {
                    used.add(fi.receiverNode());
                }
                if (fi.valueNode() != null) {
                    used.add(fi.valueNode());
                }
            }
            case ReturnInstructionNode ri -> {
                if (ri.returnValueNode() != null) {
                    used.add(ri.returnValueNode());
                }
            }
            case BranchInstructionNode bi -> {
                used.add(bi.leftNode());
                if (bi.rightNode() != null) {
                    used.add(bi.rightNode());
                }
            }
            case SwitchInstructionNode sw -> used.add(sw.keyNode());
            case ConvertInstructionNode ci -> used.add(ci.operandNode());
            case ArrayLoadInstructionNode al -> {
                used.add(al.arrayNode());
                used.add(al.indexNode());
            }
            case ArrayLengthInstructionNode al -> used.add(al.arrayNode());
            case InvokeInstructionNode ii -> {
                if (ii.receiverNode() != null) {
                    used.add(ii.receiverNode());
                }
                used.addAll(ii.arguments());
            }
            case InvokeDynamicInstructionNode idi -> used.addAll(idi.arguments());
            case TypeCheckInstructionNode tc -> used.add(tc.targetNode());
            case NewArrayInstructionNode na -> used.add(na.lengthNode());
            case NewMultiArrayInstructionNode nma -> used.addAll(nma.dimensionNodes());
            case io.smallrye.simple_ir.node.BinaryOperatorInstructionNode bo -> {
                used.add(bo.leftNode());
                used.add(bo.rightNode());
            }
            case io.smallrye.simple_ir.node.UnaryOperatorInstructionNode uo -> used.add(uo.operandNode());
            case io.smallrye.simple_ir.node.MonitorInstructionNode mi -> used.add(mi.objectNode());
            case io.smallrye.simple_ir.node.ThrowInstructionNode ti -> used.add(ti.exceptionNode());
            default -> {
            }
        }
    }

    private static Map<StackSlot, Provenance> evalStackArgs(
            Map<StackSlot, Node> targetArgs,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        if (targetArgs == null || targetArgs.isEmpty()) {
            return Map.of();
        }
        Map<StackSlot, Provenance> result = new LinkedHashMap<>();
        for (Map.Entry<StackSlot, Node> e : targetArgs.entrySet()) {
            result.put(e.getKey(),
                    evalNode(e.getValue(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                            strictVerify));
        }
        return Map.copyOf(result);
    }

    private static Provenance evalNode(
            Node node,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        if (node == null) {
            return Provenance.PLAIN;
        }
        Provenance existing = nodeProvs.get(node);
        if (existing != null) {
            return existing;
        }
        Provenance computed = computeNodeProvenance(node, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                registry, index, strictVerify);
        nodeProvs.put(node, computed);
        return computed;
    }

    private static Provenance computeNodeProvenance(
            Node node,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        return switch (node) {
            case ConstantInstructionNode ci -> ci.opcode() == Opcode.ACONST_NULL
                    ? Provenance.NULL_LITERAL
                    : Provenance.PLAIN;
            case ConstantNode cn -> cn.value() == null ? Provenance.NULL_LITERAL : Provenance.PLAIN;
            case LocalSlotNode lsn -> locals.getOrDefault(lsn.slot(), Provenance.PLAIN);
            case LoadInstructionNode li -> {
                Provenance p = locals.getOrDefault(li.slot(), Provenance.PLAIN);
                if (strictVerify && p instanceof Provenance.Conflict c) {
                    throw new IllegalArgumentException(c.reason() + " in " + methodCtx);
                }
                yield p;
            }
            case NewObjectInstructionNode no -> {
                if (registry.find(no.classDesc()).isPresent()) {
                    throw new IllegalArgumentException(
                            "Cannot instantiate @Struct/@Union class " + ClassPathIndex.binaryName(no.classDesc())
                                    + " with 'new' in " + methodCtx + "; use FFM.allocate(...) or FFM.as(...)");
                }
                yield Provenance.PLAIN;
            }
            case InitializedNode init -> {
                evalNode(init.uninitializedNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry,
                        index, strictVerify);
                yield Provenance.PLAIN;
            }
            case NewArrayInstructionNode na -> {
                evalNode(na.lengthNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                ClassDesc leaf = leafComponent(na.arrayType().classDesc());
                int rank = arrayRank(na.arrayType().classDesc());
                yield new Provenance.HeapArray(leaf, rank);
            }
            case NewMultiArrayInstructionNode nma -> {
                for (Node dim : nma.dimensionNodes()) {
                    evalNode(dim, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                            strictVerify);
                }
                yield new Provenance.HeapArray(leafComponent(nma.arrayDesc()), arrayRank(nma.arrayDesc()));
            }
            case TypeCheckInstructionNode tc -> {
                if (tc.isInstanceOf()) {
                    Provenance inner = evalNode(tc.targetNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                            registry, index, strictVerify);
                    if (strictVerify && (isStructOrStructArray(tc.targetClass(), registry)
                            || inner instanceof Provenance.Struct
                            || inner instanceof Provenance.NativeArray)) {
                        throw new IllegalArgumentException(
                                "instanceof is not supported on @Struct/@Union or native array values in " + methodCtx);
                    }
                    yield Provenance.PLAIN;
                }
                // CHECKCAST
                if (tc.targetNode() instanceof InvokeInstructionNode ii && CD_FFM.equals(ii.owner())
                        && ("allocate".equals(ii.name()) || "as".equals(ii.name()))) {
                    yield inferFfmCastProvenance(ii, tc, castSlotTypes.get(tc), methodCtx, registry, index);
                }
                Provenance inner = evalNode(tc.targetNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                        registry, index, strictVerify);
                if (strictVerify && inner == Provenance.PLAIN && isStructOrStructArray(tc.targetClass(), registry)) {
                    throw new IllegalArgumentException(
                            "Cannot cast non-struct value to " + ClassPathIndex.binaryName(tc.targetClass())
                                    + " in " + methodCtx + "; use FFM.as(...)");
                }
                yield inner;
            }
            case InvokeInstructionNode ii -> evalInvoke(ii, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                    registry, index, strictVerify);
            case InvokeDynamicInstructionNode idi -> {
                for (Node arg : idi.arguments()) {
                    Provenance ap = evalNode(arg, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry,
                            index, strictVerify);
                    if (strictVerify && isEscapingProvenance(ap, registry)) {
                        throw new IllegalArgumentException(
                                "Cannot pass @Struct/@Union or native array to invokedynamic call in " + methodCtx);
                    }
                }
                yield Provenance.PLAIN;
            }
            case FieldInstructionNode fi -> evalField(fi, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                    registry, index, strictVerify);
            case ArrayLengthInstructionNode al -> {
                Provenance ap = evalNode(al.arrayNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                        registry, index, strictVerify);
                if (strictVerify && ap instanceof Provenance.NativeArray na) {
                    long len = na.spec().remainingLengths()[0];
                    if (len <= 0L) {
                        throw new IllegalArgumentException(
                                "Cannot read .length of unsized native array in " + methodCtx
                                        + "; only @Length-annotated inline dimensions have a compile-time length");
                    }
                    if (len > Integer.MAX_VALUE) {
                        throw new IllegalArgumentException(
                                "@Length(" + len + ") exceeds Integer.MAX_VALUE for .length in " + methodCtx);
                    }
                }
                yield Provenance.PLAIN;
            }
            case ArrayLoadInstructionNode al -> evalArrayLoad(al, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                    registry, index, strictVerify);
            case ArrayStoreInstructionNode as -> {
                evalArrayStore(as, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                yield Provenance.PLAIN;
            }
            case BranchInstructionNode bi -> {
                evalBranch(bi, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify);
                yield Provenance.PLAIN;
            }
            case ReturnInstructionNode ri -> {
                if (ri.returnValueNode() != null) {
                    Provenance rp = evalNode(ri.returnValueNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls,
                            methodCtx, registry, index, strictVerify);
                    if (strictVerify && isEscapingProvenance(rp, registry)) {
                        throw new IllegalArgumentException(
                                "Cannot return @Struct/@Union or native array from non-@Link/@Dispatch method " + methodCtx);
                    }
                }
                yield Provenance.PLAIN;
            }
            case ConvertInstructionNode ci -> {
                evalNode(ci.operandNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                yield Provenance.PLAIN;
            }
            case io.smallrye.simple_ir.node.BinaryOperatorInstructionNode bo -> {
                evalNode(bo.leftNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                evalNode(bo.rightNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                yield Provenance.PLAIN;
            }
            case io.smallrye.simple_ir.node.UnaryOperatorInstructionNode uo -> {
                evalNode(uo.operandNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                yield Provenance.PLAIN;
            }
            case io.smallrye.simple_ir.node.ThrowInstructionNode ti -> {
                evalNode(ti.exceptionNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify);
                yield Provenance.PLAIN;
            }
            case io.smallrye.simple_ir.node.MonitorInstructionNode mi -> {
                Provenance mp = evalNode(mi.objectNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                        registry, index, strictVerify);
                if (strictVerify && (mp instanceof Provenance.Struct || mp instanceof Provenance.NativeArray)) {
                    throw new IllegalArgumentException("Cannot synchronize on @Struct/@Union or native array in " + methodCtx);
                }
                yield Provenance.PLAIN;
            }
            default -> Provenance.PLAIN;
        };
    }

    private static Provenance evalInvoke(
            InvokeInstructionNode ii,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        if (ii.receiverNode() != null) {
            Provenance rp = evalNode(ii.receiverNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                    registry, index, strictVerify);
            if (strictVerify && isEscapingProvenance(rp, registry)) {
                throw new IllegalArgumentException(
                        "Cannot invoke instance method " + ClassPathIndex.binaryName(ii.owner()) + "." + ii.name()
                                + " on @Struct/@Union or native array in " + methodCtx);
            }
        }
        List<Provenance> argProvs = new ArrayList<>(ii.arguments().size());
        for (Node arg : ii.arguments()) {
            argProvs.add(evalNode(arg, locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                    strictVerify));
        }

        if (CD_FFM.equals(ii.owner())) {
            String name = ii.name();
            if ("allocate".equals(name) || "as".equals(name)) {
                if (strictVerify && !wrappedFfmCalls.contains(ii)) {
                    throw new IllegalArgumentException(
                            "Cannot infer target type for FFM." + name + "(...) in " + methodCtx
                                    + "; assign to a typed variable, cast, or pass to a typed parameter");
                }
                return Provenance.PLAIN;
            }
            if ("segment".equals(name)) {
                if (strictVerify) {
                    Provenance p = argProvs.getFirst();
                    if (!(p instanceof Provenance.Struct || p instanceof Provenance.NativeArray)) {
                        throw new IllegalArgumentException(
                                "FFM.segment(...) requires a @Struct/@Union or native array argument in " + methodCtx
                                        + " (found " + p + ")");
                    }
                }
                return Provenance.PLAIN;
            }
            if ("sizeof".equals(name) || "layout".equals(name)) {
                if (strictVerify) {
                    ClassDesc target = constantClassValue(ii.arguments().getFirst());
                    if (target == null || registry.find(target).isEmpty()) {
                        throw new IllegalArgumentException(
                                "FFM." + name + "(...) requires a compile-time @Struct/@Union class literal in " + methodCtx);
                    }
                }
                return Provenance.PLAIN;
            }
            if (PRIMITIVE_ALLOCATOR_AS_TYPES.containsKey(name)) {
                String asType = PRIMITIVE_ALLOCATOR_AS_TYPES.get(name);
                ClassDesc leaf = PRIMITIVE_ALLOCATOR_LEAF.get(name);
                StructModel.LeafKind leafKind = CD_MemorySegment.equals(leaf)
                        ? StructModel.LeafKind.MEMORY_SEGMENT
                        : StructModel.LeafKind.PRIMITIVE;
                return new Provenance.NativeArray(new NativeArraySpec(
                        leafKind, leaf, asType, false, 1, new long[] { -1L }, false));
            }
            throw new IllegalArgumentException("Unsupported FFM method: " + name + " in " + methodCtx);
        }

        if (strictVerify) {
            boolean linkOrDispatch = isLinkOrDispatchCall(ii, index);
            if (!linkOrDispatch) {
                for (Provenance ap : argProvs) {
                    if (isEscapingProvenance(ap, registry)) {
                        throw new IllegalArgumentException(
                                "Cannot pass @Struct/@Union or native array to non-FFM method "
                                        + ClassPathIndex.binaryName(ii.owner()) + "." + ii.name() + " in " + methodCtx
                                        + "; use FFM.segment(...) if you need the backing MemorySegment");
                    }
                }
            } else {
                MethodTypeDesc targetDesc = ii.methodType().toMethodTypeDesc();
                for (int i = 0; i < targetDesc.parameterCount(); i++) {
                    ClassDesc paramDesc = targetDesc.parameterType(i);
                    Provenance argProv = argProvs.get(i);
                    if (registry.find(paramDesc).isPresent()) {
                        if (argProv != Provenance.NULL_LITERAL
                                && !(argProv instanceof Provenance.Struct s && s.structType().equals(paramDesc))) {
                            throw new IllegalArgumentException(
                                    "Incompatible argument " + argProv + " for @Link/@Dispatch parameter "
                                            + ClassPathIndex.binaryName(paramDesc) + " in " + methodCtx);
                        }
                    } else if (paramDesc.isArray()) {
                        if (argProv instanceof Provenance.NativeArray) {
                            throw new IllegalArgumentException(
                                    "Cannot pass native array to @Link/@Dispatch array parameter in " + methodCtx
                                            + "; declare parameter as MemorySegment and pass FFM.segment(...)");
                        }
                        if (isStructOrStructArray(paramDesc, registry)) {
                            ClassDesc leaf = leafComponent(paramDesc);
                            if (argProv != Provenance.NULL_LITERAL
                                    && !(argProv instanceof Provenance.HeapArray ha && ha.rank() == 1
                                            && ha.leafType().equals(leaf))) {
                                throw new IllegalArgumentException(
                                        "Incompatible argument " + argProv + " for @Link/@Dispatch struct array parameter "
                                                + ClassPathIndex.binaryName(leaf) + "[] in " + methodCtx);
                            }
                        }
                    } else if (isEscapingProvenance(argProv, registry)) {
                        throw new IllegalArgumentException(
                                "Cannot pass @Struct/@Union or native array to non-struct @Link/@Dispatch parameter "
                                        + ClassPathIndex.binaryName(ii.owner()) + "." + ii.name() + " in " + methodCtx
                                        + "; use FFM.segment(...) if you need the backing MemorySegment");
                    }
                }
            }
        }
        if (isLinkOrDispatchCall(ii, index)) {
            ClassDesc retDesc = ii.methodType().returnType().classDesc();
            if (registry.find(retDesc).isPresent()) {
                return new Provenance.Struct(retDesc);
            }
        }
        return Provenance.PLAIN;
    }

    private static Provenance inferFfmCastProvenance(
            InvokeInstructionNode ii,
            TypeCheckInstructionNode tc,
            JavaType storeSlotType,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index) {
        ClassDesc target = tc.targetClass();
        String name = ii.name();
        int paramCount = ii.methodType().parameterCount();
        boolean isCountAllocate = "allocate".equals(name) && paramCount > 0
                && ii.methodType().parameterType(paramCount - 1).equals(io.smallrye.simple_ir.type.JavaTypes.JT_LONG);

        if ("allocate".equals(name) && !isCountAllocate) {
            // Single struct/union allocation
            if (!target.isClassOrInterface() || registry.find(target).isEmpty()) {
                throw new IllegalArgumentException(
                        "FFM.allocate(...) target type must be a @Struct or @Union class in " + methodCtx
                                + ", got " + target.displayName());
            }
            return new Provenance.Struct(target);
        }

        if ("as".equals(name) && !target.isArray()) {
            if (!target.isClassOrInterface() || registry.find(target).isEmpty()) {
                throw new IllegalArgumentException(
                        "FFM.as(...) target type must be a @Struct, @Union, or array type in " + methodCtx
                                + ", got " + target.displayName());
            }
            return new Provenance.Struct(target);
        }

        // Array target (either FFM.allocate(..., count) or FFM.as(seg) with array target)
        if (!target.isArray()) {
            throw new IllegalArgumentException(
                    "FFM.allocate(..., count) requires an array target type in " + methodCtx
                            + ", got " + target.displayName());
        }
        JavaType effectiveType = tc.targetType();
        if (storeSlotType != null && storeSlotType.classDesc().equals(target)) {
            effectiveType = storeSlotType;
        }
        NativeArraySpec spec = buildNativeArraySpecFromJavaType(effectiveType, target, methodCtx, registry, index);
        return new Provenance.NativeArray(spec);
    }

    private static NativeArraySpec buildNativeArraySpecFromJavaType(
            JavaType javaType,
            ClassDesc arrayDesc,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index) {
        int rank = arrayRank(arrayDesc);
        long[] lengths = new long[rank];
        Arrays.fill(lengths, -1L);

        JavaType cur = javaType;
        for (int d = 0; d < rank; d++) {
            if (cur instanceof JavaType.Array arr) {
                Long len = readLengthAnnotation(arr.invisibleAnnotations());
                if (len != null) {
                    if (len <= 0L) {
                        throw new IllegalArgumentException("@Length must be positive in " + methodCtx);
                    }
                    lengths[d] = len;
                }
                cur = arr.componentType();
            }
        }
        String explicitAs = readAsAnnotation(cur.invisibleAnnotations());
        boolean hasByValue = hasAnnotation(cur.invisibleAnnotations(), StructModel.CD_BY_VALUE.descriptorString());
        ClassDesc leafDesc = leafComponent(arrayDesc);

        StructModel.LeafKind leafKind;
        String defaultAs;
        if (leafDesc.isPrimitive()) {
            leafKind = StructModel.LeafKind.PRIMITIVE;
            defaultAs = defaultAsForPrimitive(leafDesc);
            if ("ptr".equals(explicitAs) || "void_".equals(explicitAs)) {
                throw new IllegalArgumentException("Incompatible @As(" + explicitAs + ") on primitive array in " + methodCtx);
            }
        } else if (CD_MemorySegment.equals(leafDesc)) {
            leafKind = StructModel.LeafKind.MEMORY_SEGMENT;
            defaultAs = "ptr";
        } else if (CD_String.equals(leafDesc)) {
            leafKind = StructModel.LeafKind.STRING;
            defaultAs = "ptr";
        } else if (registry.find(leafDesc).isPresent()) {
            leafKind = StructModel.LeafKind.STRUCT;
            defaultAs = "ptr";
            // FFM.allocate/as of StructFoo[] defaults to contiguous by-value struct array
            hasByValue = true;
        } else if (index.implementsInterface(leafDesc, StructModel.CD_NATIVE_INT_VALUED)) {
            leafKind = StructModel.LeafKind.ENUM;
            defaultAs = "stdc_int";
        } else {
            throw new IllegalArgumentException(
                    "Unsupported native array element type " + leafDesc.displayName() + " in " + methodCtx);
        }

        if (rank > 1) {
            for (int d = 1; d < rank; d++) {
                if (lengths[d] <= 0) {
                    throw new IllegalArgumentException(
                            "Multi-dimensional native array allocation/view requires @Length on inner dimensions in "
                                    + methodCtx);
                }
            }
        }
        String effectiveAs = explicitAs != null ? explicitAs : defaultAs;
        return new NativeArraySpec(leafKind, leafDesc, effectiveAs, hasByValue, rank, lengths, false);
    }

    private static Provenance evalField(
            FieldInstructionNode fi,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        Optional<StructModel> ownerOpt = registry.find(fi.owner());
        if (ownerOpt.isEmpty()) {
            if (fi.receiverNode() != null) {
                Provenance rp = evalNode(fi.receiverNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                        registry, index, strictVerify);
                if (strictVerify && isEscapingProvenance(rp, registry)) {
                    throw new IllegalArgumentException("Cannot access non-struct field on @Struct/@Union in " + methodCtx);
                }
            }
            if (fi.valueNode() != null) {
                Provenance vp = evalNode(fi.valueNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                        registry, index, strictVerify);
                if (strictVerify && isEscapingProvenance(vp, registry)) {
                    throw new IllegalArgumentException(
                            "Cannot store @Struct/@Union or native array into non-struct field "
                                    + ClassPathIndex.binaryName(fi.owner()) + "." + fi.name() + " in " + methodCtx);
                }
            }
            return Provenance.PLAIN;
        }

        if (fi.opcode() == Opcode.GETSTATIC || fi.opcode() == Opcode.PUTSTATIC) {
            if (fi.valueNode() != null) {
                Provenance vp = evalNode(fi.valueNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                        registry, index, strictVerify);
                if (strictVerify && isEscapingProvenance(vp, registry)) {
                    throw new IllegalArgumentException("Cannot store @Struct/@Union in static field in " + methodCtx);
                }
            }
            return Provenance.PLAIN;
        }

        StructModel model = ownerOpt.get();
        StructModel.MemberModel member = model.member(fi.name());
        if (member == null) {
            throw new IllegalArgumentException("Unknown struct member " + model.binaryName() + "." + fi.name());
        }
        Provenance recvProv = evalNode(fi.receiverNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                registry, index, strictVerify);
        if (strictVerify) {
            if (!(recvProv instanceof Provenance.Struct s && s.structType().equals(model.classDesc()))) {
                throw new IllegalArgumentException(
                        "Field access " + model.binaryName() + "." + fi.name() + " requires "
                                + model.binaryName() + " provenance in " + methodCtx + " (found " + recvProv + ")");
            }
        }
        if (fi.opcode() == Opcode.PUTFIELD) {
            Provenance valProv = evalNode(fi.valueNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx,
                    registry, index, strictVerify);
            if (strictVerify) {
                validateFieldWrite(model, member, valProv, methodCtx);
            }
            return Provenance.PLAIN;
        }
        return provenanceOfMemberRead(member);
    }

    private static void validateFieldWrite(StructModel model, StructModel.MemberModel member, Provenance valProv,
            String methodCtx) {
        String fieldCtx = model.binaryName() + "." + member.name() + " in " + methodCtx;
        switch (member.kind()) {
            case PRIMITIVE, ENUM, STRING, MEMORY_SEGMENT -> {
                if (valProv != Provenance.PLAIN && valProv != Provenance.NULL_LITERAL) {
                    throw new IllegalArgumentException("Incompatible value " + valProv + " for scalar field " + fieldCtx);
                }
            }
            case STRUCT_PTR -> {
                if (valProv != Provenance.NULL_LITERAL
                        && !(valProv instanceof Provenance.Struct s && s.structType().equals(member.leafClass()))) {
                    throw new IllegalArgumentException("Incompatible value " + valProv + " for struct pointer " + fieldCtx);
                }
            }
            case STRUCT_BY_VALUE -> {
                if (!(valProv instanceof Provenance.Struct s && s.structType().equals(member.leafClass()))) {
                    throw new IllegalArgumentException(
                            "Writing @ByValue field " + fieldCtx + " requires a non-null "
                                    + ClassPathIndex.binaryName(member.leafClass()) + " value");
                }
            }
            case ARRAY -> {
                if (member.isInlineArray()) {
                    throw new IllegalArgumentException(
                            "Cannot reassign inline @Length array field " + fieldCtx + "; mutate its elements instead");
                }
                if (valProv != Provenance.NULL_LITERAL && !(valProv instanceof Provenance.NativeArray)) {
                    throw new IllegalArgumentException(
                            "Writing pointer array field " + fieldCtx + " requires a native array or null (found "
                                    + valProv + ")");
                }
            }
        }
    }

    private static Provenance provenanceOfMemberRead(StructModel.MemberModel member) {
        return switch (member.kind()) {
            case PRIMITIVE, ENUM, STRING, MEMORY_SEGMENT -> Provenance.PLAIN;
            case STRUCT_PTR, STRUCT_BY_VALUE -> new Provenance.Struct(member.leafClass());
            case ARRAY -> new Provenance.NativeArray(new NativeArraySpec(
                    member.leafKind(),
                    member.leafClass(),
                    member.asTypeName(),
                    member.leafByValue(),
                    member.arrayRank(),
                    member.inlineLengths().clone(),
                    member.isInlinePointerArray()
                            || (!member.isInlineArray() && member.leafKind() == StructModel.LeafKind.STRUCT
                                    && !member.leafByValue())));
        };
    }

    private static Provenance evalArrayLoad(
            ArrayLoadInstructionNode al,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        Provenance arrProv = evalNode(al.arrayNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry,
                index, strictVerify);
        evalNode(al.indexNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify);
        if (arrProv instanceof Provenance.HeapArray ha) {
            if (registry.find(ha.leafType()).isPresent()) {
                return ha.rank() == 1
                        ? new Provenance.Struct(ha.leafType())
                        : new Provenance.HeapArray(ha.leafType(), ha.rank() - 1);
            }
            return Provenance.PLAIN;
        }
        if (arrProv instanceof Provenance.NativeArray na) {
            NativeArraySpec spec = na.spec();
            if (spec.remainingDims() > 1) {
                int nextDims = spec.remainingDims() - 1;
                long[] nextLens = Arrays.copyOfRange(spec.remainingLengths(), 1, spec.remainingDims());
                boolean nextPtrElems = spec.pointerElements() && nextLens[0] > 0L;
                return new Provenance.NativeArray(new NativeArraySpec(
                        spec.leafKind(), spec.leafClass(), spec.asTypeName(),
                        spec.byValue(), nextDims, nextLens, nextPtrElems));
            }
            if (spec.leafKind() == StructModel.LeafKind.STRUCT) {
                return new Provenance.Struct(spec.leafClass());
            }
            return Provenance.PLAIN;
        }
        if (strictVerify && arrProv instanceof Provenance.Conflict c) {
            throw new IllegalArgumentException(c.reason() + " in " + methodCtx);
        }
        return Provenance.PLAIN;
    }

    private static void evalArrayStore(
            ArrayStoreInstructionNode as,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        Provenance arrProv = evalNode(as.arrayNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry,
                index, strictVerify);
        evalNode(as.indexNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index, strictVerify);
        Provenance valProv = evalNode(as.valueNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry,
                index, strictVerify);
        if (!strictVerify) {
            return;
        }
        if (arrProv instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent()) {
            if (ha.rank() == 1) {
                if (valProv != Provenance.NULL_LITERAL
                        && !(valProv instanceof Provenance.Struct s && s.structType().equals(ha.leafType()))) {
                    throw new IllegalArgumentException(
                            "Storing into " + ClassPathIndex.binaryName(ha.leafType())
                                    + "[] requires matching struct or null in " + methodCtx);
                }
            }
            return;
        }
        if (arrProv instanceof Provenance.NativeArray na) {
            NativeArraySpec spec = na.spec();
            if (spec.remainingDims() > 1) {
                throw new IllegalArgumentException(
                        "Cannot assign sub-array of multi-dimensional native array in " + methodCtx);
            }
            if (spec.leafKind() == StructModel.LeafKind.STRUCT) {
                if (spec.byValue()) {
                    if (!(valProv instanceof Provenance.Struct s && s.structType().equals(spec.leafClass()))) {
                        throw new IllegalArgumentException(
                                "Storing into by-value struct array requires non-null "
                                        + ClassPathIndex.binaryName(spec.leafClass()) + " in " + methodCtx);
                    }
                } else if (valProv != Provenance.NULL_LITERAL
                        && !(valProv instanceof Provenance.Struct s && s.structType().equals(spec.leafClass()))) {
                    throw new IllegalArgumentException(
                            "Storing into struct pointer array requires matching struct or null in " + methodCtx);
                }
            } else if (valProv != Provenance.PLAIN && valProv != Provenance.NULL_LITERAL) {
                throw new IllegalArgumentException("Incompatible element stored into native array in " + methodCtx);
            }
            return;
        }
        if (valProv instanceof Provenance.Struct || valProv instanceof Provenance.NativeArray) {
            throw new IllegalArgumentException(
                    "Cannot store @Struct/@Union or native array into non-FFM array in " + methodCtx);
        }
    }

    private static void evalBranch(
            BranchInstructionNode bi,
            Map<LocalSlot, Provenance> locals,
            Map<Node, Provenance> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Set<InvokeInstructionNode> wrappedFfmCalls,
            String methodCtx,
            StructRegistry registry,
            ClassPathIndex index,
            boolean strictVerify) {
        Provenance lp = evalNode(bi.leftNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                strictVerify);
        Provenance rp = bi.isTwoOperand()
                ? evalNode(bi.rightNode(), locals, nodeProvs, castSlotTypes, wrappedFfmCalls, methodCtx, registry, index,
                        strictVerify)
                : Provenance.PLAIN;
        if (!strictVerify) {
            return;
        }
        if ((bi.opcode() == Opcode.IF_ACMPEQ || bi.opcode() == Opcode.IF_ACMPNE)
                && (isStructOrNative(lp) || isStructOrNative(rp))) {
            boolean ok = (isStructOrNative(lp) && (rp == Provenance.NULL_LITERAL || lp.equals(rp)))
                    || (isStructOrNative(rp) && (lp == Provenance.NULL_LITERAL || lp.equals(rp)));
            if (!ok) {
                throw new IllegalArgumentException(
                        "Cannot compare @Struct/@Union or native array with " + (isStructOrNative(lp) ? rp : lp)
                                + " in " + methodCtx);
            }
        }
    }

    private static boolean isStructOrNative(Provenance p) {
        return p instanceof Provenance.Struct || p instanceof Provenance.NativeArray;
    }

    private static boolean isEscapingProvenance(Provenance p, StructRegistry registry) {
        return p instanceof Provenance.Struct
                || p instanceof Provenance.NativeArray
                || (p instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent());
    }

    private static boolean requiresTransform(Provenance p) {
        return p instanceof Provenance.Struct || p instanceof Provenance.NativeArray;
    }

    private static boolean requiresSlotErasure(Provenance p) {
        return p instanceof Provenance.Struct || p instanceof Provenance.NativeArray;
    }

    private static void recordSlotUse(Map<LocalSlot, SlotReplacements> targets, LocalSlot slot, Provenance prov,
            StructRegistry registry, String methodCtx) {
        if (prov == null || prov == Provenance.PLAIN) {
            return;
        }
        if (prov instanceof Provenance.Conflict c) {
            throw new IllegalArgumentException(c.reason() + " (slot=" + slot + ") in " + methodCtx);
        }
        SlotReplacements sr = targets.computeIfAbsent(slot, ignored -> new SlotReplacements());
        if (prov instanceof Provenance.Struct || prov instanceof Provenance.NativeArray) {
            sr.needsSeg = true;
        } else if (prov instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent()) {
            sr.heapArrayRank = ha.rank();
        } else if (prov == Provenance.NULL_LITERAL) {
            ClassDesc desc = slot.type().classDesc();
            if (desc.isArray() && isStructOrStructArray(desc, registry)) {
                sr.heapArrayRank = arrayRank(desc);
            } else if (desc.isClassOrInterface() && registry.find(desc).isPresent()) {
                sr.needsSeg = true;
            }
        }
    }

    private static Provenance initialProvenanceForType(JavaType type, StructRegistry registry) {
        ClassDesc cd = type.classDesc();
        if (cd.isArray()) {
            return new Provenance.HeapArray(leafComponent(cd), arrayRank(cd));
        }
        return Provenance.PLAIN;
    }

    // =========================================================================
    // Phase 4b: SimpleIR Lowering Pass
    // =========================================================================

    private static void lower(MethodBody body, String methodCtx, SimpleIR ir, StructRegistry registry,
            ClassPathIndex index, AnalysisResult analysis) {
        LayoutConstantBuilder layouts = new LayoutConstantBuilder(registry);
        JavaType jtSegment = ir.typeOf(CD_MemorySegment);

        // Allocate replacement DynamicLocalSlots for all erased local live ranges
        Map<LocalSlot, AllocatedSlots> replacementSlots = new IdentityHashMap<>();
        for (Map.Entry<LocalSlot, SlotReplacements> e : analysis.slotTargets().entrySet()) {
            LocalSlot oldSlot = e.getKey();
            SlotReplacements sr = e.getValue();
            if (!sr.needsSeg && sr.heapArrayRank <= 0) {
                continue;
            }
            DynamicLocalSlot segSlot = sr.needsSeg ? body.allocateLocal(jtSegment, oldSlot.name()) : null;
            DynamicLocalSlot arrSlot = sr.heapArrayRank > 0
                    ? body.allocateLocal(jtSegment.arrayType(sr.heapArrayRank), oldSlot.name())
                    : null;
            replacementSlots.put(oldSlot, new AllocatedSlots(segSlot, arrSlot));
        }

        // First, lower expression trees and rewrite instructions in each block
        for (BlockRef ref : List.copyOf(body.blocks())) {
            BasicBlock block = body.block(ref);
            if (block == null) {
                continue;
            }
            Map<Node, Provenance> nodeProvs = analysis.nodeProvs().getOrDefault(ref, Map.of());
            Map<StackSlot, Provenance> inStacks = analysis.inStacks().getOrDefault(ref, Map.of());

            BasicBlock.Builder bb = BasicBlock.builder(ref);
            for (LocalSlot active : block.activeLocalSlots()) {
                AllocatedSlots alloc = replacementSlots.get(active);
                if (alloc != null) {
                    if (alloc.segSlot() != null) {
                        bb.declareLocal(alloc.segSlot());
                    }
                    if (alloc.arrSlot() != null) {
                        bb.declareLocal(alloc.arrSlot());
                    }
                    if (!isStructOrStructArray(active.type().classDesc(), registry)) {
                        bb.declareLocal(active);
                    }
                } else {
                    bb.declareLocal(active);
                }
            }
            for (Map.Entry<LocalSlot, LocalSlotNode> lse : block.localSlots().entrySet()) {
                AllocatedSlots alloc = replacementSlots.get(lse.getKey());
                if (alloc != null) {
                    if (alloc.segSlot() != null) {
                        bb.localSlot(alloc.segSlot(), alloc.segSlot().type());
                    }
                    if (alloc.arrSlot() != null) {
                        bb.localSlot(alloc.arrSlot(), alloc.arrSlot().type());
                    }
                    if (!isStructOrStructArray(lse.getKey().type().classDesc(), registry)) {
                        bb.localSlot(lse.getValue());
                    }
                } else {
                    bb.localSlot(lse.getValue());
                }
            }
            for (Map.Entry<StackSlot, StackSlotNode> sse : block.stackSlots().entrySet()) {
                Provenance sp = inStacks.getOrDefault(sse.getKey(), Provenance.PLAIN);
                if (sp instanceof Provenance.Struct || sp instanceof Provenance.NativeArray) {
                    bb.stackSlot(sse.getKey(), jtSegment);
                } else if (sp instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent()) {
                    bb.stackSlot(sse.getKey(), jtSegment.arrayType(ha.rank()));
                } else {
                    bb.stackSlot(sse.getValue());
                }
            }
            for (ExceptionHandlerEntry eh : block.exceptionHandlers()) {
                bb.onException(eh.catchType(), eh.handlerBlock());
            }

            Map<Node, Node> loweredNodes = new IdentityHashMap<>();
            Set<Node> emittedNodes = Collections.newSetFromMap(new IdentityHashMap<>());
            // Pre-map stack slot nodes to updated stack slot nodes if needed
            for (Map.Entry<StackSlot, StackSlotNode> sse : block.stackSlots().entrySet()) {
                StackSlotNode rebuilt = bb.stackSlots().get(sse.getKey());
                if (rebuilt != sse.getValue()) {
                    loweredNodes.put(sse.getValue(), rebuilt);
                }
                emittedNodes.add(rebuilt);
            }

            for (InstructionNode ins : block.instructions()) {
                Node replacement = lowerInstruction(ins, bb, nodeProvs, loweredNodes, replacementSlots,
                        analysis.castSlotTypes(), layouts, ir, registry, index, methodCtx);
                if (replacement instanceof InstructionNode repIns) {
                    if (emittedNodes.add(repIns)) {
                        bb.append(repIns);
                    }
                    loweredNodes.put(ins, repIns);
                } else if (replacement != null) {
                    // Pure expression node (e.g. StackSlotNode / ConstantNode)
                    loweredNodes.put(ins, replacement);
                }
            }
            body.replaceBlock(block, bb.build());
        }
    }

    private static Node lowerNode(
            Node node,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        if (node == null) {
            return null;
        }
        Node cached = loweredNodes.get(node);
        if (cached != null) {
            return cached;
        }
        if (node instanceof InitializedNode init) {
            Node uninit = lowerNode(init.uninitializedNode(), bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            Node inv = lowerNode(init.initInvokeNode(), bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            if ((uninit != init.uninitializedNode() || inv != init.initInvokeNode())
                    && inv instanceof InvokeInstructionNode invNode) {
                InitializedNode updated = new InitializedNode(init.location(), init.type(), uninit, invNode);
                loweredNodes.put(node, updated);
                return updated;
            }
            return node;
        }
        if (node instanceof InstructionNode ins) {
            Node lowered = lowerInstruction(ins, bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            loweredNodes.put(node, lowered);
            return lowered;
        }
        return node;
    }

    private static LocalSlot pickSlot(LocalSlot oldSlot, Provenance prov,
            Map<LocalSlot, AllocatedSlots> replacementSlots, StructRegistry registry) {
        AllocatedSlots alloc = replacementSlots.get(oldSlot);
        if (alloc == null) {
            return oldSlot;
        }
        if (prov instanceof Provenance.Struct || prov instanceof Provenance.NativeArray) {
            return alloc.segSlot() != null ? alloc.segSlot() : oldSlot;
        }
        if (prov instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent()) {
            return alloc.arrSlot() != null ? alloc.arrSlot() : oldSlot;
        }
        if (prov == Provenance.NULL_LITERAL) {
            if (alloc.segSlot() != null && (alloc.arrSlot() == null || !oldSlot.type().isArray())) {
                return alloc.segSlot();
            }
            if (alloc.arrSlot() != null) {
                return alloc.arrSlot();
            }
        }
        return oldSlot;
    }

    private static Node lowerInstruction(
            InstructionNode ins,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        return switch (ins) {
            case LoadInstructionNode li -> {
                LocalSlot rep = pickSlot(li.slot(), nodeProvs.get(li), replacementSlots, registry);
                yield rep != li.slot() ? new LoadInstructionNode(li.location(), li.opcode(), rep) : li;
            }
            case StoreInstructionNode si -> {
                Node val = lowerNode(si.valueNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                        registry, index, methodCtx);
                LocalSlot rep = pickSlot(si.slot(), nodeProvs.get(si.valueNode()), replacementSlots, registry);
                if (rep != si.slot() || val != si.valueNode()) {
                    yield new StoreInstructionNode(si.location(), si.opcode(), rep, val);
                }
                yield si;
            }
            case NewArrayInstructionNode na -> {
                Node len = lowerNode(na.lengthNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts,
                        ir, registry, index, methodCtx);
                ClassDesc leaf = leafComponent(na.arrayType().classDesc());
                if (registry.find(leaf).isPresent()) {
                    int rank = arrayRank(na.arrayType().classDesc());
                    yield new NewArrayInstructionNode(na.location(), ir.typeOf(CD_MemorySegment).arrayType(rank), len);
                }
                yield len != na.lengthNode() ? new NewArrayInstructionNode(na.location(), na.arrayType(), len) : na;
            }
            case NewMultiArrayInstructionNode nma -> {
                List<Node> dims = lowerList(nma.dimensionNodes(), bb, nodeProvs, loweredNodes, replacementSlots,
                        castSlotTypes, layouts, ir, registry, index, methodCtx);
                ClassDesc leaf = leafComponent(nma.arrayDesc());
                if (registry.find(leaf).isPresent()) {
                    int rank = arrayRank(nma.arrayDesc());
                    ClassDesc erased = CD_MemorySegment;
                    for (int i = 0; i < rank; i++) {
                        erased = erased.arrayType();
                    }
                    yield new NewMultiArrayInstructionNode(nma.location(), erased, nma.dimensions(), dims);
                }
                yield new NewMultiArrayInstructionNode(nma.location(), nma.arrayDesc(), nma.dimensions(), dims);
            }
            case TypeCheckInstructionNode tc -> {
                if (tc.isCheckCast() && tc.targetNode() instanceof InvokeInstructionNode ii && CD_FFM.equals(ii.owner())
                        && ("allocate".equals(ii.name()) || "as".equals(ii.name()))) {
                    yield lowerFfmCast(ii, tc, bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                            registry, index, methodCtx);
                }
                Node inner = lowerNode(tc.targetNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts,
                        ir, registry, index, methodCtx);
                if (tc.isCheckCast() && isStructOrStructArray(tc.targetClass(), registry)) {
                    // Provenance-verified struct/array cast is erased
                    yield inner;
                }
                yield inner != tc.targetNode()
                        ? new TypeCheckInstructionNode(tc.location(), tc.opcode(), tc.targetType(), inner)
                        : tc;
            }
            case InvokeInstructionNode ii -> {
                if (CD_FFM.equals(ii.owner()) && ("allocate".equals(ii.name()) || "as".equals(ii.name()))) {
                    // Lowered by the enclosing CHECKCAST TypeCheckInstructionNode
                    yield null;
                }
                yield lowerInvoke(ii, bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
            }
            case FieldInstructionNode fi -> lowerField(fi, bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                    layouts, ir, registry, index);
            case ArrayLengthInstructionNode al -> lowerArrayLength(al, bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            case ArrayLoadInstructionNode al -> lowerArrayLoad(al, bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            case ArrayStoreInstructionNode as -> lowerArrayStore(as, bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            case BranchInstructionNode bi -> lowerBranch(bi, bb, nodeProvs, loweredNodes, replacementSlots,
                    castSlotTypes, layouts, ir, registry, index, methodCtx);
            case GotoInstructionNode gi -> {
                Map<StackSlot, Node> args = lowerMap(gi.targetArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                        castSlotTypes, layouts, ir, registry, index, methodCtx);
                yield args == gi.targetArgs() ? gi
                        : new GotoInstructionNode(gi.location(), gi.opcode(), gi.targetBlock(), args);
            }
            case TableSwitchInstructionNode sw -> {
                Node key = lowerNode(sw.keyNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                        registry, index, methodCtx);
                Map<StackSlot, Node> defArgs = lowerMap(sw.defaultArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                        castSlotTypes, layouts, ir, registry, index, methodCtx);
                List<SwitchCase> newCases = new ArrayList<>(sw.cases().size());
                for (SwitchCase sc : sw.cases()) {
                    Map<StackSlot, Node> cArgs = lowerMap(sc.targetArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                            castSlotTypes, layouts, ir, registry, index, methodCtx);
                    newCases.add(new SwitchCase(sc.caseValue(), sc.targetBlock(), cArgs));
                }
                yield new TableSwitchInstructionNode(sw.location(), key, sw.lowValue(), sw.highValue(), sw.defaultBlock(),
                        defArgs, newCases);
            }
            case LookupSwitchInstructionNode sw -> {
                Node key = lowerNode(sw.keyNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                        registry, index, methodCtx);
                Map<StackSlot, Node> defArgs = lowerMap(sw.defaultArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                        castSlotTypes, layouts, ir, registry, index, methodCtx);
                List<SwitchCase> newCases = new ArrayList<>(sw.cases().size());
                for (SwitchCase sc : sw.cases()) {
                    Map<StackSlot, Node> cArgs = lowerMap(sc.targetArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                            castSlotTypes, layouts, ir, registry, index, methodCtx);
                    newCases.add(new SwitchCase(sc.caseValue(), sc.targetBlock(), cArgs));
                }
                yield new LookupSwitchInstructionNode(sw.location(), key, sw.defaultBlock(), defArgs, newCases);
            }
            case ReturnInstructionNode ri -> {
                Node rv = lowerNode(ri.returnValueNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield rv != ri.returnValueNode() ? new ReturnInstructionNode(ri.location(), ri.opcode(), rv) : ri;
            }
            case ConvertInstructionNode ci -> {
                Node op = lowerNode(ci.operandNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield op != ci.operandNode()
                        ? new ConvertInstructionNode(ci.location(), ci.opcode(), ci.fromType(), ci.toType(), op)
                        : ci;
            }
            case io.smallrye.simple_ir.node.BinaryOperatorInstructionNode bo -> {
                Node l = lowerNode(bo.leftNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                Node r = lowerNode(bo.rightNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield (l != bo.leftNode() || r != bo.rightNode())
                        ? new io.smallrye.simple_ir.node.BinaryOperatorInstructionNode(bo.location(), bo.opcode(), l, r)
                        : bo;
            }
            case io.smallrye.simple_ir.node.UnaryOperatorInstructionNode uo -> {
                Node op = lowerNode(uo.operandNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield op != uo.operandNode()
                        ? new io.smallrye.simple_ir.node.UnaryOperatorInstructionNode(uo.location(), uo.opcode(), op)
                        : uo;
            }
            case io.smallrye.simple_ir.node.ThrowInstructionNode ti -> {
                Node ex = lowerNode(ti.exceptionNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield ex != ti.exceptionNode() ? new io.smallrye.simple_ir.node.ThrowInstructionNode(ti.location(), ex) : ti;
            }
            case io.smallrye.simple_ir.node.MonitorInstructionNode mi -> {
                Node obj = lowerNode(mi.objectNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield obj != mi.objectNode()
                        ? new io.smallrye.simple_ir.node.MonitorInstructionNode(mi.location(), mi.opcode(), obj)
                        : mi;
            }
            case InvokeDynamicInstructionNode idi -> {
                List<Node> args = lowerList(idi.arguments(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                        layouts, ir, registry, index, methodCtx);
                yield args.equals(idi.arguments()) ? idi
                        : new InvokeDynamicInstructionNode(idi.location(), idi.name(), idi.methodType(),
                                idi.bootstrapMethod(), idi.bootstrapArgs(), args);
            }
            default -> ins;
        };
    }

    private static Node lowerFfmCast(
            InvokeInstructionNode ii,
            TypeCheckInstructionNode tc,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        Location loc = ii.location();
        List<Node> args = lowerList(ii.arguments(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes,
                layouts, ir, registry, index, methodCtx);
        Provenance prov = nodeProvs.get(tc);
        if (prov == null) {
            prov = inferFfmCastProvenance(ii, tc, castSlotTypes.get(tc), methodCtx, registry, null);
        }

        if ("allocate".equals(ii.name())) {
            boolean hasAllocator = !args.isEmpty() && ii.methodType().parameterType(0).classDesc().equals(CD_SegmentAllocator);
            Node allocatorNode = hasAllocator ? args.getFirst() : autoArenaNode(loc, ir);

            if (prov instanceof Provenance.Struct s) {
                StructModel model = registry.find(s.structType()).orElseThrow();
                InstructionNode layoutNode = requireLayoutNode(loc, model, layouts, ir);
                bb.append(layoutNode);
                return new InvokeInstructionNode(loc, Opcode.INVOKEINTERFACE, CD_SegmentAllocator, "allocate",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout)),
                        true, allocatorNode, List.of(layoutNode));
            }
            if (prov instanceof Provenance.NativeArray na) {
                NativeArraySpec spec = na.spec();
                Node countNode = hasAllocator ? args.get(1) : args.getFirst();
                ConstantDesc elemLayoutDesc = layouts.leafLayoutDesc(spec.leafKind(), spec.leafClass(), spec.asTypeName());
                Node elemLayoutNode;
                if (spec.leafKind() == StructModel.LeafKind.STRUCT) {
                    InstructionNode req = requireLayoutNode(loc, registry.find(spec.leafClass()).orElseThrow(), layouts, ir);
                    bb.append(req);
                    elemLayoutNode = req;
                } else {
                    elemLayoutNode = new ConstantNode(loc, ir.typeOf(LayoutConstantBuilder.CD_ValueLayout), elemLayoutDesc);
                }
                long strideMul = 1L;
                for (int d = 1; d < spec.remainingDims(); d++) {
                    strideMul *= spec.remainingLengths()[d];
                }
                if (strideMul > 1L) {
                    InstructionNode mul = new io.smallrye.simple_ir.node.BinaryOperatorInstructionNode(
                            loc, Opcode.LMUL, countNode, new ConstantInstructionNode(loc, Opcode.LDC2_W, strideMul));
                    bb.append(mul);
                    countNode = mul;
                }
                return new InvokeInstructionNode(loc, Opcode.INVOKEINTERFACE, CD_SegmentAllocator, "allocate",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout, CD_long)),
                        true, allocatorNode, List.of(elemLayoutNode, countNode));
            }
        }

        // FFM.as(seg)
        Node segNode = args.getFirst();
        if (prov instanceof Provenance.Struct s) {
            StructModel model = registry.find(s.structType()).orElseThrow();
            InstructionNode layoutNode = requireLayoutNode(loc, model, layouts, ir);
            bb.append(layoutNode);
            return new InvokeInstructionNode(loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps,
                    "reinterpretStruct",
                    ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_MemoryLayout)),
                    false, null, List.of(segNode, layoutNode));
        }
        return new InvokeInstructionNode(loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps,
                "reinterpretArray",
                ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment)),
                false, null, List.of(segNode));
    }

    private static Node lowerInvoke(
            InvokeInstructionNode ii,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        Location loc = ii.location();
        Node recv = lowerNode(ii.receiverNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        List<Node> args = lowerList(ii.arguments(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        if (CD_FFM.equals(ii.owner())) {
            String name = ii.name();
            if ("segment".equals(name)) {
                return args.getFirst();
            }
            if ("sizeof".equals(name)) {
                ClassDesc target = constantClassValue(ii.arguments().getFirst());
                StructModel model = registry.find(target).orElseThrow();
                InstructionNode layoutNode = requireLayoutNode(loc, model, layouts, ir);
                bb.append(layoutNode);
                return new InvokeInstructionNode(loc, Opcode.INVOKEINTERFACE, CD_MemoryLayout, "byteSize",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_long)), true, layoutNode, List.of());
            }
            if ("layout".equals(name)) {
                ClassDesc target = constantClassValue(ii.arguments().getFirst());
                StructModel model = registry.find(target).orElseThrow();
                return requireLayoutNode(loc, model, layouts, ir);
            }
            if (PRIMITIVE_ALLOCATOR_AS_TYPES.containsKey(name)) {
                String asType = PRIMITIVE_ALLOCATOR_AS_TYPES.get(name);
                boolean hasAlloc = args.size() == 2;
                Node allocatorNode = hasAlloc ? args.getFirst() : autoArenaNode(loc, ir);
                Node countNode = hasAlloc ? args.get(1) : args.getFirst();
                Node layoutNode = new ConstantNode(loc, ir.typeOf(LayoutConstantBuilder.CD_ValueLayout),
                        LayoutConstantBuilder.storageLayoutDesc("_", asType));
                return new InvokeInstructionNode(loc, Opcode.INVOKEINTERFACE, CD_SegmentAllocator, "allocate",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout, CD_long)),
                        true, allocatorNode, List.of(layoutNode, countNode));
            }
        }
        MethodTypeDesc rawMtd = ii.methodType().toMethodTypeDesc();
        if (hasStructSignature(rawMtd, registry) && isLinkOrDispatchCall(ii, index)) {
            MethodTypeDesc erasedMtd = eraseStructMethodType(rawMtd, registry);
            String bridgeName = Generator.erasedBridgeName(ii.name(), rawMtd);
            return new InvokeInstructionNode(loc, ii.opcode(), ii.owner(), bridgeName,
                    ir.methodTypeOf(erasedMtd), ii.isInterface(), recv, args);
        }
        if (recv == ii.receiverNode() && sameNodes(args, ii.arguments())) {
            return ii;
        }
        return new InvokeInstructionNode(loc, ii.opcode(), ii.owner(), ii.name(), ii.methodType(), ii.isInterface(), recv,
                args);
    }

    private static boolean sameNodes(List<Node> a, List<Node> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }

    private static Node lowerField(
            FieldInstructionNode fi,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index) {
        Optional<StructModel> ownerOpt = registry.find(fi.owner());
        if (ownerOpt.isEmpty() || fi.opcode() == Opcode.GETSTATIC || fi.opcode() == Opcode.PUTSTATIC) {
            Node recv = lowerNode(fi.receiverNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                    registry, index, "");
            Node val = lowerNode(fi.valueNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                    registry, index, "");
            InstructionNode updated = fi;
            if (fi.receiverNode() != null && recv != fi.receiverNode()) {
                updated = updated.withReplacedInput(fi.receiverNode(), recv);
            }
            if (fi.valueNode() != null && val != fi.valueNode()) {
                updated = updated.withReplacedInput(fi.valueNode(), val);
            }
            return updated;
        }
        Location loc = fi.location();
        StructModel model = ownerOpt.get();
        StructModel.MemberModel member = model.member(fi.name());
        Node recv = lowerNode(fi.receiverNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, "");

        if (fi.opcode() == Opcode.GETFIELD) {
            return switch (member.kind()) {
                case PRIMITIVE, ENUM, STRING, MEMORY_SEGMENT -> {
                    ClassDesc retDesc = member.fieldType();
                    yield new InvokeDynamicInstructionNode(
                            loc,
                            member.name(),
                            ir.methodTypeOf(MethodTypeDesc.of(retDesc, CD_MemorySegment)),
                            LayoutConstantBuilder.BSM_STRUCT_GET,
                            List.of(layouts.layoutDesc(model), layouts.memberAsTypeDesc(model, member)),
                            List.of(recv));
                }
                case STRUCT_PTR -> {
                    InstructionNode offsetNode = requireOffsetNode(loc, model, member, layouts, ir);
                    bb.append(offsetNode);
                    StructModel target = registry.find(member.leafClass()).orElseThrow();
                    InstructionNode targetLayoutNode = requireLayoutNode(loc, target, layouts, ir);
                    bb.append(targetLayoutNode);
                    yield new InvokeInstructionNode(
                            loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "readStructPtr",
                            ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long, CD_MemoryLayout)),
                            false, null, List.of(recv, offsetNode, targetLayoutNode));
                }
                case STRUCT_BY_VALUE -> {
                    InstructionNode offsetNode = requireOffsetNode(loc, model, member, layouts, ir);
                    bb.append(offsetNode);
                    StructModel target = registry.find(member.leafClass()).orElseThrow();
                    InstructionNode targetLayoutNode = requireLayoutNode(loc, target, layouts, ir);
                    bb.append(targetLayoutNode);
                    yield new InvokeInstructionNode(
                            loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "sliceStruct",
                            ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long, CD_MemoryLayout)),
                            false, null, List.of(recv, offsetNode, targetLayoutNode));
                }
                case ARRAY -> {
                    InstructionNode offsetNode = requireOffsetNode(loc, model, member, layouts, ir);
                    bb.append(offsetNode);
                    if (!member.isInlineArray()) {
                        yield new InvokeInstructionNode(
                                loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "readArrayPtr",
                                ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long)),
                                false, null, List.of(recv, offsetNode));
                    }
                    Node elemLayoutNode;
                    if (member.isInlinePointerArray()) {
                        elemLayoutNode = new ConstantNode(loc, ir.typeOf(LayoutConstantBuilder.CD_ValueLayout),
                                LayoutConstantBuilder.storageLayoutDesc("_", "ptr"));
                    } else if (member.leafKind() == StructModel.LeafKind.STRUCT) {
                        InstructionNode req = requireLayoutNode(loc, registry.find(member.leafClass()).orElseThrow(), layouts,
                                ir);
                        bb.append(req);
                        elemLayoutNode = req;
                    } else {
                        elemLayoutNode = new ConstantNode(loc, ir.typeOf(LayoutConstantBuilder.CD_ValueLayout),
                                LayoutConstantBuilder.storageLayoutDesc("_", member.asTypeName()));
                    }
                    Node countNode = new ConstantInstructionNode(loc, Opcode.LDC2_W, member.totalInlineElementCount());
                    yield new InvokeInstructionNode(
                            loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "sliceArray",
                            ir.methodTypeOf(
                                    MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long, CD_MemoryLayout, CD_long)),
                            false, null, List.of(recv, offsetNode, elemLayoutNode, countNode));
                }
            };
        }

        // PUTFIELD
        Node val = lowerNode(fi.valueNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, "");
        return switch (member.kind()) {
            case PRIMITIVE, ENUM, STRING, MEMORY_SEGMENT -> new InvokeDynamicInstructionNode(
                    loc,
                    member.name(),
                    ir.methodTypeOf(MethodTypeDesc.of(CD_void, CD_MemorySegment, member.fieldType())),
                    LayoutConstantBuilder.BSM_STRUCT_SET,
                    List.of(layouts.layoutDesc(model), layouts.memberAsTypeDesc(model, member)),
                    List.of(recv, val));
            case STRUCT_PTR -> new InvokeDynamicInstructionNode(
                    loc,
                    member.name(),
                    ir.methodTypeOf(MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_MemorySegment)),
                    LayoutConstantBuilder.BSM_STRUCT_SET,
                    List.of(layouts.layoutDesc(model), "ptr"),
                    List.of(recv, val));
            case STRUCT_BY_VALUE -> {
                InstructionNode offsetNode = requireOffsetNode(loc, model, member, layouts, ir);
                bb.append(offsetNode);
                StructModel target = registry.find(member.leafClass()).orElseThrow();
                InstructionNode targetLayoutNode = requireLayoutNode(loc, target, layouts, ir);
                bb.append(targetLayoutNode);
                yield new InvokeInstructionNode(
                        loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "copyStruct",
                        ir.methodTypeOf(
                                MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_long, CD_MemorySegment, CD_MemoryLayout)),
                        false, null, List.of(recv, offsetNode, val, targetLayoutNode));
            }
            case ARRAY -> new InvokeDynamicInstructionNode(
                    loc,
                    member.name(),
                    ir.methodTypeOf(MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_MemorySegment)),
                    LayoutConstantBuilder.BSM_STRUCT_SET,
                    List.of(layouts.layoutDesc(model), "ptr"),
                    List.of(recv, val));
        };
    }

    private static Node lowerArrayLength(
            ArrayLengthInstructionNode al,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        Provenance ap = nodeProvs.get(al.arrayNode());
        Node arr = lowerNode(al.arrayNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        if (ap instanceof Provenance.NativeArray na) {
            return intConst(al.location(), (int) na.spec().remainingLengths()[0]);
        }
        return arr != al.arrayNode() ? new ArrayLengthInstructionNode(al.location(), arr) : al;
    }

    private static Node lowerArrayLoad(
            ArrayLoadInstructionNode al,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        Location loc = al.location();
        Provenance ap = nodeProvs.get(al.arrayNode());
        Node arr = lowerNode(al.arrayNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        Node idx = lowerNode(al.indexNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        if (ap instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent()) {
            InstructionNode load = new ArrayLoadInstructionNode(loc, Opcode.AALOAD, arr, idx);
            if (ha.rank() == 1) {
                bb.append(load);
                StructModel target = registry.find(ha.leafType()).orElseThrow();
                InstructionNode targetLayout = requireLayoutNode(loc, target, layouts, ir);
                bb.append(targetLayout);
                return new InvokeInstructionNode(
                        loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "reinterpretStruct",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_MemoryLayout)),
                        false, null, List.of(load, targetLayout));
            }
            return load;
        }
        if (ap instanceof Provenance.NativeArray na) {
            NativeArraySpec spec = na.spec();
            InstructionNode idxLong = new ConvertInstructionNode(loc, Opcode.I2L, TypeKind.INT, TypeKind.LONG, idx);
            bb.append(idxLong);
            if (spec.remainingDims() > 1) {
                if (spec.remainingLengths()[1] > 0) {
                    long stride = 1L;
                    for (int d = 1; d < spec.remainingDims(); d++) {
                        stride *= spec.remainingLengths()[d];
                    }
                    Node elemLayout;
                    if (spec.leafKind() == StructModel.LeafKind.STRUCT && !spec.pointerElements()) {
                        InstructionNode req = requireLayoutNode(loc, registry.find(spec.leafClass()).orElseThrow(), layouts,
                                ir);
                        bb.append(req);
                        elemLayout = req;
                    } else {
                        elemLayout = new ConstantNode(loc, ir.typeOf(LayoutConstantBuilder.CD_ValueLayout),
                                LayoutConstantBuilder.storageLayoutDesc("_",
                                        spec.pointerElements() ? "ptr" : spec.asTypeName()));
                    }
                    return new InvokeInstructionNode(
                            loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "sliceArrayElement",
                            ir.methodTypeOf(
                                    MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long, CD_MemoryLayout, CD_long)),
                            false, null,
                            List.of(arr, idxLong, elemLayout, new ConstantInstructionNode(loc, Opcode.LDC2_W, stride)));
                }
                return new InvokeInstructionNode(
                        loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "readArrayPtrAtIndex",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long)),
                        false, null, List.of(arr, idxLong));
            }
            if (spec.leafKind() == StructModel.LeafKind.STRUCT) {
                StructModel target = registry.find(spec.leafClass()).orElseThrow();
                InstructionNode targetLayout = requireLayoutNode(loc, target, layouts, ir);
                bb.append(targetLayout);
                if (spec.byValue()) {
                    return new InvokeInstructionNode(
                            loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "sliceArrayElement",
                            ir.methodTypeOf(
                                    MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long, CD_MemoryLayout, CD_long)),
                            false, null,
                            List.of(arr, idxLong, targetLayout, new ConstantInstructionNode(loc, Opcode.LCONST_1, 1L)));
                }
                return new InvokeInstructionNode(
                        loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "readStructPtrAtIndex",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_long, CD_MemoryLayout)),
                        false, null, List.of(arr, idxLong, targetLayout));
            }
            ClassDesc retDesc = al.type().classDesc();
            return new InvokeDynamicInstructionNode(
                    loc,
                    spec.asTypeName(),
                    ir.methodTypeOf(MethodTypeDesc.of(retDesc, CD_MemorySegment, CD_long)),
                    LayoutConstantBuilder.BSM_ARRAY_GET,
                    List.of(),
                    List.of(arr, idxLong));
        }
        return (arr != al.arrayNode() || idx != al.indexNode())
                ? new ArrayLoadInstructionNode(loc, al.opcode(), arr, idx)
                : al;
    }

    private static Node lowerArrayStore(
            ArrayStoreInstructionNode as,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        Location loc = as.location();
        Provenance ap = nodeProvs.get(as.arrayNode());
        Node arr = lowerNode(as.arrayNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        Node idx = lowerNode(as.indexNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        Node val = lowerNode(as.valueNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        if (ap instanceof Provenance.HeapArray ha && registry.find(ha.leafType()).isPresent()) {
            return new ArrayStoreInstructionNode(loc, Opcode.AASTORE, arr, idx, val);
        }
        if (ap instanceof Provenance.NativeArray na) {
            NativeArraySpec spec = na.spec();
            InstructionNode idxLong = new ConvertInstructionNode(loc, Opcode.I2L, TypeKind.INT, TypeKind.LONG, idx);
            bb.append(idxLong);
            if (spec.leafKind() == StructModel.LeafKind.STRUCT) {
                if (spec.byValue()) {
                    StructModel target = registry.find(spec.leafClass()).orElseThrow();
                    InstructionNode targetLayout = requireLayoutNode(loc, target, layouts, ir);
                    bb.append(targetLayout);
                    return new InvokeInstructionNode(
                            loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "copyStructAtIndex",
                            ir.methodTypeOf(
                                    MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_long, CD_MemorySegment, CD_MemoryLayout)),
                            false, null, List.of(arr, idxLong, val, targetLayout));
                }
                return new InvokeDynamicInstructionNode(
                        loc,
                        "ptr",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_long, CD_MemorySegment)),
                        LayoutConstantBuilder.BSM_ARRAY_SET,
                        List.of(),
                        List.of(arr, idxLong, val));
            }
            ClassDesc valDesc = switch (spec.leafKind()) {
                case PRIMITIVE, ENUM, STRING, MEMORY_SEGMENT -> spec.leafClass();
                case STRUCT -> CD_MemorySegment;
            };
            return new InvokeDynamicInstructionNode(
                    loc,
                    spec.asTypeName(),
                    ir.methodTypeOf(MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_long, valDesc)),
                    LayoutConstantBuilder.BSM_ARRAY_SET,
                    List.of(),
                    List.of(arr, idxLong, val));
        }
        return (arr != as.arrayNode() || idx != as.indexNode() || val != as.valueNode())
                ? new ArrayStoreInstructionNode(loc, as.opcode(), arr, idx, val)
                : as;
    }

    private static Node lowerBranch(
            BranchInstructionNode bi,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        Location loc = bi.location();
        Provenance lp = nodeProvs.get(bi.leftNode());
        Provenance rp = bi.isTwoOperand() ? nodeProvs.get(bi.rightNode()) : null;
        Node left = lowerNode(bi.leftNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                registry, index, methodCtx);
        Node right = bi.isTwoOperand()
                ? lowerNode(bi.rightNode(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                        registry, index, methodCtx)
                : null;
        Map<StackSlot, Node> targetArgs = lowerMap(bi.targetArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                castSlotTypes, layouts, ir, registry, index, methodCtx);
        Map<StackSlot, Node> elseArgs = lowerMap(bi.elseArgs(), bb, nodeProvs, loweredNodes, replacementSlots,
                castSlotTypes, layouts, ir, registry, index, methodCtx);

        if ((bi.opcode() == Opcode.IFNULL || bi.opcode() == Opcode.IFNONNULL) && isStructOrNative(lp)) {
            InstructionNode isNullCall = new InvokeInstructionNode(
                    loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "isNullSegment",
                    ir.methodTypeOf(MethodTypeDesc.of(CD_boolean, CD_MemorySegment)),
                    false, null, List.of(left));
            bb.append(isNullCall);
            Opcode op = bi.opcode() == Opcode.IFNULL ? Opcode.IFNE : Opcode.IFEQ;
            return new BranchInstructionNode(loc, op, isNullCall, bi.targetBlock(), targetArgs, bi.elseBlock(), elseArgs);
        }
        if ((bi.opcode() == Opcode.IF_ACMPEQ || bi.opcode() == Opcode.IF_ACMPNE)
                && (isStructOrNative(lp) || isStructOrNative(rp))) {
            boolean eq = bi.opcode() == Opcode.IF_ACMPEQ;
            if (lp == Provenance.NULL_LITERAL || rp == Provenance.NULL_LITERAL) {
                Node nonNull = lp == Provenance.NULL_LITERAL ? right : left;
                InstructionNode isNullCall = new InvokeInstructionNode(
                        loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "isNullSegment",
                        ir.methodTypeOf(MethodTypeDesc.of(CD_boolean, CD_MemorySegment)),
                        false, null, List.of(nonNull));
                bb.append(isNullCall);
                return new BranchInstructionNode(loc, eq ? Opcode.IFNE : Opcode.IFEQ, isNullCall,
                        bi.targetBlock(), targetArgs, bi.elseBlock(), elseArgs);
            }
            InstructionNode sameCall = new InvokeInstructionNode(
                    loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "sameAddress",
                    ir.methodTypeOf(MethodTypeDesc.of(CD_boolean, CD_MemorySegment, CD_MemorySegment)),
                    false, null, List.of(left, right));
            bb.append(sameCall);
            return new BranchInstructionNode(loc, eq ? Opcode.IFNE : Opcode.IFEQ, sameCall,
                    bi.targetBlock(), targetArgs, bi.elseBlock(), elseArgs);
        }
        return new BranchInstructionNode(loc, bi.opcode(), left, right, bi.targetBlock(), targetArgs, bi.elseBlock(),
                elseArgs);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static List<Node> lowerList(
            List<Node> nodes,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        if (nodes.isEmpty()) {
            return nodes;
        }
        List<Node> out = new ArrayList<>(nodes.size());
        for (Node n : nodes) {
            out.add(lowerNode(n, bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir, registry,
                    index, methodCtx));
        }
        return List.copyOf(out);
    }

    private static Map<StackSlot, Node> lowerMap(
            Map<StackSlot, Node> map,
            BasicBlock.Builder bb,
            Map<Node, Provenance> nodeProvs,
            Map<Node, Node> loweredNodes,
            Map<LocalSlot, AllocatedSlots> replacementSlots,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            LayoutConstantBuilder layouts,
            SimpleIR ir,
            StructRegistry registry,
            ClassPathIndex index,
            String methodCtx) {
        if (map == null || map.isEmpty()) {
            return map;
        }
        Map<StackSlot, Node> out = new LinkedHashMap<>();
        boolean changed = false;
        for (Map.Entry<StackSlot, Node> e : map.entrySet()) {
            Node n = lowerNode(e.getValue(), bb, nodeProvs, loweredNodes, replacementSlots, castSlotTypes, layouts, ir,
                    registry, index, methodCtx);
            if (n != e.getValue()) {
                changed = true;
            }
            out.put(e.getKey(), n);
        }
        return changed ? Map.copyOf(out) : map;
    }

    private static Node autoArenaNode(Location loc, SimpleIR ir) {
        return new ConstantNode(loc, ir.typeOf(CD_Arena), DynamicConstantDesc.ofNamed(
                Generator.CD_Bootstraps_autoArena, "_", CD_Arena));
    }

    private static InstructionNode requireLayoutNode(Location loc, StructModel model, LayoutConstantBuilder layouts,
            SimpleIR ir) {
        Node raw = new ConstantNode(loc, ir.typeOf(model.kind() == StructModel.Kind.STRUCT
                ? LayoutConstantBuilder.CD_StructLayout
                : LayoutConstantBuilder.CD_UnionLayout), layouts.layoutDesc(model));
        return new InvokeInstructionNode(
                loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "requireLayout",
                ir.methodTypeOf(MethodTypeDesc.of(CD_MemoryLayout, CD_MemoryLayout, CD_String)),
                false, null,
                List.of(raw, new ConstantInstructionNode(loc, Opcode.LDC, model.binaryName())));
    }

    private static InstructionNode requireOffsetNode(Location loc, StructModel model, StructModel.MemberModel member,
            LayoutConstantBuilder layouts, SimpleIR ir) {
        Node raw = new ConstantNode(loc, ir.typeOf(CD_long), layouts.fieldOffsetDesc(model, member.name()));
        return new InvokeInstructionNode(
                loc, Opcode.INVOKESTATIC, LayoutConstantBuilder.CD_Bootstraps, "requireOffset",
                ir.methodTypeOf(MethodTypeDesc.of(CD_long, CD_long, CD_String)),
                false, null,
                List.of(raw, new ConstantInstructionNode(loc, Opcode.LDC, model.binaryName() + "." + member.name())));
    }

    private static ConstantInstructionNode intConst(Location loc, int value) {
        Opcode op = switch (value) {
            case -1 -> Opcode.ICONST_M1;
            case 0 -> Opcode.ICONST_0;
            case 1 -> Opcode.ICONST_1;
            case 2 -> Opcode.ICONST_2;
            case 3 -> Opcode.ICONST_3;
            case 4 -> Opcode.ICONST_4;
            case 5 -> Opcode.ICONST_5;
            default -> (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) ? Opcode.BIPUSH
                    : (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) ? Opcode.SIPUSH : Opcode.LDC;
        };
        return new ConstantInstructionNode(loc, op, value);
    }

    private static boolean isLinkOrDispatchCall(InvokeInstructionNode ii, ClassPathIndex index) {
        Optional<io.smallrye.ffm.maven.ClassPathIndex> idxOpt = Optional.ofNullable(index);
        if (idxOpt.isEmpty()) {
            return false;
        }
        Optional<java.lang.classfile.ClassModel> cmOpt = index.findClass(ii.owner());
        if (cmOpt.isEmpty()) {
            return false;
        }
        MethodTypeDesc targetDesc = ii.methodType().toMethodTypeDesc();
        for (MethodModel mm : cmOpt.get().methods()) {
            if (mm.methodName().equalsString(ii.name()) && mm.methodTypeSymbol().equals(targetDesc)) {
                Optional<RuntimeInvisibleAnnotationsAttribute> ria = mm
                        .findAttribute(Attributes.runtimeInvisibleAnnotations());
                if (ria.isPresent()) {
                    for (Annotation ann : ria.get().annotations()) {
                        ClassDesc ad = ClassDesc.ofDescriptor(ann.className().stringValue());
                        if (CD_Link.equals(ad) || CD_Dispatch.equals(ad)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static ClassDesc constantClassValue(Node node) {
        Object val = switch (node) {
            case ConstantInstructionNode ci -> ci.constantValue();
            case ConstantNode cn -> cn.value();
            default -> null;
        };
        return val instanceof ClassDesc cd ? cd : null;
    }

    private static ClassDesc leafComponent(ClassDesc desc) {
        ClassDesc cur = desc;
        while (cur.isArray()) {
            cur = cur.componentType();
        }
        return cur;
    }

    private static int arrayRank(ClassDesc desc) {
        int rank = 0;
        ClassDesc cur = desc;
        while (cur.isArray()) {
            rank++;
            cur = cur.componentType();
        }
        return rank;
    }

    private static Long readLengthAnnotation(List<Annotation> anns) {
        for (Annotation ann : anns) {
            if (StructModel.CD_LENGTH.descriptorString().equals(ann.className().stringValue())) {
                for (AnnotationElement el : ann.elements()) {
                    if ("value".equals(el.name().stringValue())) {
                        if (el.value() instanceof AnnotationValue.OfLong ol) {
                            return ol.longValue();
                        }
                        if (el.value() instanceof AnnotationValue.OfInt oi) {
                            return (long) oi.intValue();
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String readAsAnnotation(List<Annotation> anns) {
        for (Annotation ann : anns) {
            if (StructModel.CD_AS.descriptorString().equals(ann.className().stringValue())) {
                for (AnnotationElement el : ann.elements()) {
                    if ("value".equals(el.name().stringValue()) && el.value() instanceof AnnotationValue.OfEnum oe) {
                        return oe.constantName().stringValue();
                    }
                }
            }
        }
        return null;
    }

    private static boolean hasAnnotation(List<Annotation> anns, String desc) {
        for (Annotation ann : anns) {
            if (desc.equals(ann.className().stringValue())) {
                return true;
            }
        }
        return false;
    }

    private static String defaultAsForPrimitive(ClassDesc prim) {
        return switch (prim.descriptorString()) {
            case "Z" -> "stdc_bool";
            case "B" -> "s8";
            case "S" -> "s16";
            case "C" -> "u16";
            case "I" -> "s32";
            case "J" -> "s64";
            case "F" -> "f32";
            case "D" -> "f64";
            default -> throw new IllegalStateException("Unexpected primitive: " + prim);
        };
    }

    // =========================================================================
    // Provenance & Result Types
    // =========================================================================

    private sealed interface Provenance {
        Plain PLAIN = new Plain();
        NullLiteral NULL_LITERAL = new NullLiteral();

        record Plain() implements Provenance {
        }

        record NullLiteral() implements Provenance {
        }

        record Struct(ClassDesc structType) implements Provenance {
        }

        record HeapArray(ClassDesc leafType, int rank) implements Provenance {
        }

        record NativeArray(NativeArraySpec spec) implements Provenance {
            @Override
            public boolean equals(Object obj) {
                return obj instanceof NativeArray other && spec.equals(other.spec);
            }

            @Override
            public int hashCode() {
                return spec.hashCode();
            }
        }

        record Conflict(String reason) implements Provenance {
        }

        static Provenance join(Provenance a, Provenance b) {
            if (a == null) {
                return b;
            }
            if (b == null || a.equals(b)) {
                return a;
            }
            if (a == NULL_LITERAL) {
                return b;
            }
            if (b == NULL_LITERAL) {
                return a;
            }
            if (a instanceof Conflict) {
                return a;
            }
            if (b instanceof Conflict) {
                return b;
            }
            return new Conflict("Incompatible provenance merge between " + a + " and " + b);
        }
    }

    private record NativeArraySpec(
            StructModel.LeafKind leafKind,
            ClassDesc leafClass,
            String asTypeName,
            boolean byValue,
            int remainingDims,
            long[] remainingLengths,
            boolean pointerElements) {

        @Override
        public boolean equals(Object obj) {
            return obj instanceof NativeArraySpec other
                    && leafKind == other.leafKind
                    && leafClass.equals(other.leafClass)
                    && asTypeName.equals(other.asTypeName)
                    && byValue == other.byValue
                    && remainingDims == other.remainingDims
                    && pointerElements == other.pointerElements
                    && Arrays.equals(remainingLengths, other.remainingLengths);
        }

        @Override
        public int hashCode() {
            int result = leafKind.hashCode();
            result = 31 * result + leafClass.hashCode();
            result = 31 * result + asTypeName.hashCode();
            result = 31 * result + Boolean.hashCode(byValue);
            result = 31 * result + remainingDims;
            result = 31 * result + Boolean.hashCode(pointerElements);
            result = 31 * result + Arrays.hashCode(remainingLengths);
            return result;
        }

        @Override
        public String toString() {
            return "NativeArraySpec[leafKind=" + leafKind
                    + ", leafClass=" + leafClass.displayName()
                    + ", asType=" + asTypeName
                    + ", byValue=" + byValue
                    + ", dims=" + remainingDims
                    + ", lengths=" + Arrays.toString(remainingLengths)
                    + ", pointerElements=" + pointerElements + "]";
        }
    }

    private static final class SlotReplacements {
        boolean needsSeg;
        int heapArrayRank;
    }

    private record AllocatedSlots(DynamicLocalSlot segSlot, DynamicLocalSlot arrSlot) {
    }

    private record AnalysisResult(
            boolean needsTransform,
            Map<BlockRef, Map<StackSlot, Provenance>> inStacks,
            Map<BlockRef, Map<Node, Provenance>> nodeProvs,
            Map<TypeCheckInstructionNode, JavaType> castSlotTypes,
            Map<LocalSlot, SlotReplacements> slotTargets) {
    }
}
