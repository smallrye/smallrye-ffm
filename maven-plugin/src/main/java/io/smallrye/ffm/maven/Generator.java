package io.smallrye.ffm.maven;

import static java.lang.classfile.ClassFile.*;
import static java.lang.constant.ConstantDescs.*;

import java.lang.classfile.AccessFlags;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.MethodElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.MethodParameterInfo;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleParameterAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleTypeAnnotationsAttribute;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.Arena;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.lang.reflect.AccessFlag;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import io.smallrye.simple_ir.BasicBlock;
import io.smallrye.simple_ir.BlockRef;
import io.smallrye.simple_ir.MethodBody;
import io.smallrye.simple_ir.SimpleIR;
import io.smallrye.simple_ir.node.ConstantInstructionNode;
import io.smallrye.simple_ir.node.ConstantNode;
import io.smallrye.simple_ir.node.InstructionNode;
import io.smallrye.simple_ir.node.InvokeInstructionNode;
import io.smallrye.simple_ir.node.Node;

/**
 * The actual SmallRye FFM code generator.
 */
public final class Generator {
    private Generator() {
    }

    /**
     * Process a single element.
     *
     * @param zb the class builder (must not be {@code null})
     * @param cm the class model (must not be {@code null})
     * @param ce the class element (must not be {@code null})
     * @param warnings the receiver of warning messages (must not be {@code null})
     * @return {@code true} if the class was transformed, or {@code false} if it was not
     */
    public static boolean processElement(final ClassBuilder zb, final ClassModel cm, final ClassElement ce,
            final Consumer<String> warnings) {
        if (ce instanceof MethodModel mm
                && (processMethodForConstants(mm, zb) || processNativeMethod(mm, cm, zb, StructRegistry.empty(), warnings))) {
            return true;
        } else {
            zb.with(ce);
            return false;
        }
    }

    /**
     * Process a single class element with full {@code SimpleIR}, struct registry, and classpath context.
     *
     * @param zb the class builder (must not be {@code null})
     * @param cm the class model (must not be {@code null})
     * @param ce the class element (must not be {@code null})
     * @param ir the {@code SimpleIR} session (must not be {@code null})
     * @param registry the validated struct/union registry (must not be {@code null})
     * @param index the classpath index (must not be {@code null})
     * @param warnings the receiver of warning messages (must not be {@code null})
     * @return {@code true} if the element was transformed, or {@code false} if it was copied unchanged
     */
    static boolean processElement(final ClassBuilder zb, final ClassModel cm, final ClassElement ce,
            final SimpleIR ir, final StructRegistry registry, final ClassPathIndex index,
            final Consumer<String> warnings) {
        if (ce instanceof MethodModel mm
                && (processMethodForConstants(mm, zb)
                        || StructLowering.processMethod(mm, ClassPathIndex.binaryName(cm.thisClass().asSymbol()),
                                zb, ir, registry, index)
                        || processNativeMethod(mm, cm, zb, registry, warnings))) {
            return true;
        } else {
            zb.with(ce);
            return false;
        }
    }

    /**
     * Transform a {@code @Struct} or {@code @Union} class element by poisoning all {@code <init>}
     * constructors so direct instantiation fails with {@link UnsupportedOperationException}, while
     * preserving the class, fields, and annotations in the output JAR.
     *
     * @param zb the class builder (must not be {@code null})
     * @param cm the class model (must not be {@code null})
     * @param ce the class element (must not be {@code null})
     * @return {@code true} if the element was modified, or {@code false} otherwise
     */
    static boolean processStructElement(final ClassBuilder zb, final ClassModel cm, final ClassElement ce) {
        if (ce instanceof MethodModel mm && mm.methodName().equalsString("<init>")) {
            if (isAlreadyPoisonedInit(mm)) {
                zb.with(ce);
                return false;
            }
            String binaryName = ClassPathIndex.binaryName(cm.thisClass().asSymbol());
            String message = "Cannot instantiate @Struct/@Union class " + binaryName
                    + "; use FFM.allocate(...) or FFM.as(...)";
            zb.withMethod(mm.methodName(), mm.methodType(), mm.flags().flagsMask(), mb -> {
                for (MethodElement me : mm.elementList()) {
                    if (me instanceof CodeAttribute) {
                        mb.withCode(cb -> {
                            cb.new_(CD_UnsupportedOperationException);
                            cb.dup();
                            cb.ldc(message);
                            cb.invokespecial(CD_UnsupportedOperationException, "<init>",
                                    MethodTypeDesc.of(CD_void, CD_String));
                            cb.athrow();
                        });
                    } else {
                        mb.with(me);
                    }
                }
            });
            return true;
        }
        zb.with(ce);
        return false;
    }

    private static boolean isAlreadyPoisonedInit(MethodModel mm) {
        if (mm.code().isEmpty()) {
            return false;
        }
        List<Instruction> insns = new ArrayList<>();
        for (CodeElement el : mm.code().get()) {
            if (el instanceof Instruction ins) {
                insns.add(ins);
            }
        }
        return insns.size() == 5
                && insns.get(0) instanceof NewObjectInstruction noi
                && noi.className().asSymbol().equals(CD_UnsupportedOperationException)
                && insns.get(1) instanceof StackInstruction si
                && si.opcode() == Opcode.DUP
                && insns.get(2) instanceof ConstantInstruction.LoadConstantInstruction
                && insns.get(3) instanceof InvokeInstruction ii
                && ii.opcode() == Opcode.INVOKESPECIAL
                && ii.owner().asSymbol().equals(CD_UnsupportedOperationException)
                && insns.get(4) instanceof ThrowInstruction;
    }

    private static boolean processMethodForConstants(MethodModel mm, ClassBuilder zb) {
        if (mm.code().isEmpty()) {
            return false;
        }
        CodeModel cm = mm.code().get();
        // Pre-scan before lifting into SimpleIR so unrelated methods pass through untouched
        boolean hasStaticMethodCall = false;
        for (CodeElement ce : cm) {
            if (ce instanceof InvokeInstruction ii
                    && ii.opcode() == Opcode.INVOKESTATIC
                    && ii.owner().asInternalName().equals("io/smallrye/ffm/Bootstraps")
                    && ii.method().name().equalsString("staticMethod")) {
                hasStaticMethodCall = true;
                break;
            }
        }
        if (!hasStaticMethodCall) {
            return false;
        }
        MethodBody body = SimpleIR.readCode(cm);
        boolean found = false;
        for (BlockRef ref : List.copyOf(body.blocks())) {
            BasicBlock block = body.block(ref);
            if (block == null) {
                continue;
            }
            for (InstructionNode ins : block.instructions()) {
                if (ins instanceof InvokeInstructionNode ii
                        && ii.opcode() == Opcode.INVOKESTATIC
                        && ii.owner().descriptorString().equals("Lio/smallrye/ffm/Bootstraps;")
                        && ii.name().equals("staticMethod")
                        && ii.arguments().size() == 4
                        && constantValue(ii.arguments().get(0)) instanceof ClassDesc owner
                        && constantValue(ii.arguments().get(1)) instanceof String methodName
                        && constantValue(ii.arguments().get(2)) instanceof String methodTypeStr
                        && constantValue(ii.arguments().get(3)) instanceof Integer isInterface) {
                    found = true;
                    DirectMethodHandleDesc mhDesc = MethodHandleDesc.ofMethod(
                            isInterface.intValue() == 0 ? DirectMethodHandleDesc.Kind.STATIC
                                    : DirectMethodHandleDesc.Kind.INTERFACE_STATIC,
                            owner,
                            methodName,
                            MethodTypeDesc.ofDescriptor(methodTypeStr));
                    ConstantNode mhConst = new ConstantNode(ii.location(),
                            SimpleIR.defaultInstance().typeOf(CD_MethodHandle), mhDesc);
                    body.replaceAllUsesWith(ii, mhConst);
                    body.transformBlock(ref, b -> b.remove(ii));
                }
            }
        }
        if (found) {
            zb.withMethod(mm.methodName(), mm.methodType(), mm.flags().flagsMask(), mb -> {
                for (MethodElement me : mm.elementList()) {
                    if (me instanceof CodeAttribute) {
                        mb.withCode(cb -> SimpleIR.writeCode(body, cb));
                    } else {
                        mb.with(me);
                    }
                }
            });
        }
        return found;
    }

    private static Object constantValue(Node node) {
        return switch (node) {
            case ConstantInstructionNode ci -> ci.constantValue();
            case ConstantNode cn -> cn.value();
            default -> null;
        };
    }

    private static final List<String> defaultLibs = List.of("<<LOADER>>", "<<SYSTEM>>");

    private static boolean processNativeMethod(MethodModel mm, final ClassModel cm, ClassBuilder zb,
            final StructRegistry registry, final Consumer<String> warnings) {
        // library search order
        List<String> libs = defaultLibs;
        // gather the class-level annotations
        Optional<RuntimeInvisibleAnnotationsAttribute> ria = cm.findAttribute(Attributes.runtimeInvisibleAnnotations());
        if (ria.isPresent()) {
            List<Annotation> annotations = ria.get().annotations();
            for (Annotation annotation : annotations) {
                switch (annotation.className().stringValue()) {
                    case "Lio/smallrye/ffm/Lib$List;" -> libs = readLibListAnnotation(annotation);
                    case "Lio/smallrye/ffm/Lib;" -> libs = readLibAnnotation(annotation);
                }
            }
        }
        // gather the method-level annotations
        ria = mm.findAttribute(Attributes.runtimeInvisibleAnnotations());
        int variadic = -1;
        if (!mm.flags().has(AccessFlag.NATIVE)) {
            return false;
        }
        boolean critical = false;
        boolean heap = false;
        boolean link = false;
        boolean dispatch = false;
        String outputCharset = null;
        String name = mm.methodName().stringValue();
        ClassDesc returnType = mm.methodTypeSymbol().returnType();
        String retAsType = returnType.descriptorString().equals("V") ? "void_" : defaultAsType(returnType);
        boolean hasTypeUseRetAs = false;
        boolean hasExplicitRetAs = false;
        boolean retByValue = false;
        Optional<RuntimeInvisibleTypeAnnotationsAttribute> rita = mm
                .findAttribute(Attributes.runtimeInvisibleTypeAnnotations());
        if (rita.isPresent()) {
            for (TypeAnnotation ta : rita.get().annotations()) {
                if (ta.targetInfo().targetType() == TypeAnnotation.TargetType.METHOD_RETURN
                        && isLeafTypePath(ta.targetPath())) {
                    String annDesc = ta.annotation().className().stringValue();
                    if (annDesc.equals("Lio/smallrye/ffm/As;")) {
                        String asName = readAsEnumName(ta.annotation());
                        if (asName != null) {
                            retAsType = asName;
                            hasTypeUseRetAs = true;
                            hasExplicitRetAs = true;
                        }
                    } else if (annDesc.equals("Lio/smallrye/ffm/ByValue;")) {
                        retByValue = true;
                    }
                }
            }
        }
        if (ria.isPresent()) {
            List<Annotation> annotations = ria.get().annotations();
            for (Annotation annotation : annotations) {
                switch (annotation.className().stringValue()) {
                    case "Lio/smallrye/ffm/Lib$List;" -> libs = readLibListAnnotation(annotation);
                    case "Lio/smallrye/ffm/Lib;" -> libs = readLibAnnotation(annotation);
                    case "Lio/smallrye/ffm/Variadic;" -> {
                        if (variadic == -1) {
                            variadic = -2;
                        } else {
                            throw new IllegalArgumentException("Multiple variadic annotations not allowed");
                        }
                    }
                    case "Lio/smallrye/ffm/Dispatch;" ->
                        dispatch = true;
                    case "Lio/smallrye/ffm/Link;" -> {
                        link = true;
                        for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "name" -> {
                                    if (value instanceof AnnotationValue.OfString os) {
                                        name = os.stringValue();
                                    }
                                }
                            }
                        }
                    }
                    case "Lio/smallrye/ffm/Critical;" -> {
                        critical = true;
                        for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "heap" -> {
                                    if (value instanceof AnnotationValue.OfBoolean ob) {
                                        heap = ob.booleanValue();
                                    }
                                }
                            }
                        }
                    }
                    case "Lio/smallrye/ffm/As;" -> {
                        if (!hasTypeUseRetAs) {
                            String asName = readAsEnumName(annotation);
                            if (asName != null) {
                                retAsType = asName;
                                hasExplicitRetAs = true;
                            }
                        }
                    }
                    case "Lio/smallrye/ffm/AsCharset;" -> {
                        loop: for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "value" -> {
                                    if (value instanceof AnnotationValue.OfString os) {
                                        outputCharset = os.stringValue();
                                    }
                                    break loop;
                                }
                            }
                        }
                    }
                }
            }
        }
        if (link && dispatch) {
            throw new IllegalArgumentException("Cannot provide both @Link and @Dispatch to the same member");
        }
        if (!(link || dispatch)) {
            return false;
        }

        MethodTypeDesc mtd = mm.methodTypeSymbol();
        int paramCnt = mtd.parameterCount();
        if (dispatch && paramCnt == 0) {
            throw firstDispatchArgViolation();
        }

        if (!isSupportedReturnType(returnType)) {
            throw new IllegalArgumentException("Native method " + methodName(cm, mm) + ": return type "
                    + typeName(returnType) + " cannot be mapped to a C type");
        }
        if (!returnType.descriptorString().equals("V") && retAsType.equals("void_")) {
            throw new IllegalArgumentException("Native method " + methodName(cm, mm)
                    + ": non-void return type " + typeName(returnType) + " cannot be annotated with @As(void_)");
        }
        Optional<StructModel> retStructOpt = registry.find(returnType);
        if (retByValue && retStructOpt.isEmpty()) {
            throw new IllegalArgumentException("Native method " + methodName(cm, mm)
                    + ": @ByValue return is only supported on @Struct/@Union types");
        }
        if (retStructOpt.isPresent() && hasExplicitRetAs) {
            throw new IllegalArgumentException("Native method " + methodName(cm, mm)
                    + ": @As cannot be used on @Struct/@Union return type " + typeName(returnType));
        }
        if (retStructOpt.isPresent() && !retByValue) {
            retAsType = "ptr";
        }

        String[] paramTypeUseAs = new String[paramCnt];
        boolean[] paramTypeUseByValue = new boolean[paramCnt];
        if (rita.isPresent()) {
            for (TypeAnnotation ta : rita.get().annotations()) {
                if (ta.targetInfo() instanceof TypeAnnotation.FormalParameterTarget fpt
                        && isLeafTypePath(ta.targetPath())) {
                    int idx = fpt.formalParameterIndex();
                    if (idx >= 0 && idx < paramCnt) {
                        String annDesc = ta.annotation().className().stringValue();
                        if (annDesc.equals("Lio/smallrye/ffm/As;")) {
                            if (dispatch && idx == 0) {
                                throw firstDispatchArgViolation();
                            }
                            String asName = readAsEnumName(ta.annotation());
                            if (asName != null) {
                                if (asName.equals("void_")) {
                                    throw new IllegalArgumentException(
                                            parameterName(cm, mm, idx) + " cannot be annotated with @As(void_)");
                                }
                                paramTypeUseAs[idx] = asName;
                            }
                        } else if (annDesc.equals("Lio/smallrye/ffm/ByValue;")) {
                            if (dispatch && idx == 0) {
                                throw firstDispatchArgViolation();
                            }
                            paramTypeUseByValue[idx] = true;
                        }
                    }
                }
            }
        }

        List<List<Annotation>> paListList = mm
                .findAttribute(Attributes.runtimeInvisibleParameterAnnotations())
                .map(RuntimeInvisibleParameterAnnotationsAttribute::parameterAnnotations)
                .orElse(Collections.nCopies(paramCnt, List.of()));

        int annOffs = Math.max(0, paramCnt - paListList.size());

        Compilers compilers = new Compilers();
        LayoutConstantBuilder layoutBuilder = new LayoutConstantBuilder(registry);
        List<Step> steps = new ArrayList<>(paramCnt * 2);
        int varOffs = mm.flags().has(AccessFlag.STATIC) ? 0 : 1;

        // LV indexes
        int capture = -1;
        boolean hasReturnParam = false;

        // handle return right away
        steps.add(new ReturnStep(retAsType));
        if (link) {
            // resolve the symbol
            steps.add(new ResolvedSymbolStep(name, libs));
        }
        if (critical || heap) {
            steps.add(new CriticalStep(heap));
        }
        int insertionPoint = steps.size();
        int slot = varOffs;
        for (int i = 0; i < paramCnt; i++) {
            List<Annotation> annotations = i < annOffs ? List.of() : paListList.get(i - annOffs);
            boolean in = false, out = false, zeroed = true, isReturn = false, hasExplicitParamAs = paramTypeUseAs[i] != null;
            String charset = null;
            String asType = paramTypeUseAs[i] != null ? paramTypeUseAs[i] : defaultAsType(mtd.parameterType(i));
            // first check annotations
            for (Annotation annotation : annotations) {
                switch (annotation.className().stringValue()) {
                    case "Lio/smallrye/ffm/As;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        hasExplicitParamAs = true;
                        if (paramTypeUseAs[i] == null) {
                            warnings.accept(parameterName(cm, mm, i)
                                    + ": @As on PARAMETER is deprecated; recompile with current smallrye-ffm");
                            String asName = readAsEnumName(annotation);
                            if (asName != null) {
                                asType = asName;
                                if (asType.equals("void_")) {
                                    throw new IllegalArgumentException(
                                            parameterName(cm, mm, i) + " cannot be annotated with @As(void_)");
                                }
                            }
                        }
                    }
                    case "Lio/smallrye/ffm/AsCharset;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        loop: for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "value" -> {
                                    if (value instanceof AnnotationValue.OfString os) {
                                        charset = os.stringValue();
                                    }
                                    break loop;
                                }
                            }
                        }
                    }
                    // explicit copy-in policy
                    case "Lio/smallrye/ffm/In;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        in = true;
                    }
                    // explicit copy-out policy
                    case "Lio/smallrye/ffm/Out;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        out = true;
                        for (AnnotationElement element : annotation.elements()) {
                            if (element.name().stringValue().equals("zeroed")
                                    && element.value() instanceof AnnotationValue.OfBoolean ob) {
                                zeroed = ob.booleanValue();
                            }
                        }
                    }
                    case "Lio/smallrye/ffm/Variadic;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        if (variadic == -1) {
                            variadic = i;
                        } else {
                            throw new IllegalArgumentException("Multiple variadic annotations not allowed");
                        }
                    }
                    case "Lio/smallrye/ffm/Return;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        if (hasReturnParam) {
                            throw new IllegalArgumentException(
                                    parameterName(cm, mm, i) + ": multiple @Return parameters are not allowed");
                        }
                        isReturn = true;
                        hasReturnParam = true;
                    }
                    case "Lio/smallrye/ffm/Capture;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        if (capture == -1) {
                            capture = i;
                        } else {
                            throw new IllegalArgumentException("Multiple capture annotations not allowed");
                        }
                        for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "errno" -> {
                                    if (value instanceof AnnotationValue.OfBoolean ob) {
                                        compilers.errno |= ob.booleanValue();
                                    }
                                }
                                case "lastError" -> {
                                    if (value instanceof AnnotationValue.OfBoolean ob) {
                                        compilers.lastError |= ob.booleanValue();
                                    }
                                }
                                case "wsaLastError" -> {
                                    if (value instanceof AnnotationValue.OfBoolean ob) {
                                        compilers.wsaLastError |= ob.booleanValue();
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ClassDesc paramTypeDesc = mtd.parameterType(i);
            String paramDesc = paramTypeDesc.descriptorString();
            if (dispatch && i == 0) {
                if (paramDesc.equals("Ljava/lang/foreign/MemorySegment;")) {
                    steps.add(insertionPoint++, new UserSymbolStep(slot));
                    slot++;
                    continue;
                } else {
                    throw firstDispatchArgViolation();
                }
            }
            Optional<StructModel> paramStructOpt = registry.find(paramTypeDesc);
            if (paramTypeUseByValue[i] && paramStructOpt.isEmpty()) {
                throw new IllegalArgumentException(
                        parameterName(cm, mm, i) + ": @ByValue is only supported on scalar @Struct/@Union types");
            }
            if (isReturn) {
                if (in || out || variadic == i || capture == i) {
                    throw new IllegalArgumentException(parameterName(cm, mm, i)
                            + ": @Return cannot be combined with @In, @Out, @Variadic, or @Capture");
                }
                if (!returnType.descriptorString().equals("V")) {
                    throw new IllegalArgumentException(
                            parameterName(cm, mm, i) + ": @Return can only be used on methods returning void");
                }
                if (paramStructOpt.isEmpty()) {
                    throw new IllegalArgumentException(
                            parameterName(cm, mm, i) + ": @Return requires a @Struct or @Union parameter");
                }
                if (hasExplicitParamAs) {
                    throw new IllegalArgumentException(
                            parameterName(cm, mm, i) + ": @As cannot be used on @Struct/@Union parameter");
                }
                StructModel sm = paramStructOpt.get();
                if (compilers.allocatorStep == null) {
                    compilers.allocatorStep = new OnDemandArenaStep();
                }
                DynamicConstantDesc<? extends MemoryLayout> retLayoutDesc = layoutBuilder.layoutDesc(sm);
                compilers.groupReturnStep = new ReturnStructStep(compilers, slot, retLayoutDesc, sm.binaryName());
                steps.set(0, new GroupReturnStep(retLayoutDesc, true));
                slot++;
                continue;
            }
            if (capture == i || isNonNativeParameter(paramDesc)) {
                if (variadic == i) {
                    throw new IllegalArgumentException(parameterName(cm, mm, i) + " cannot be annotated with @Variadic");
                }
                if (capture == i) {
                    if (paramDesc.equals("Ljava/lang/foreign/MemorySegment;")) {
                        compilers.captureStep = new UserProvidedCaptureStep(compilers, slot++);
                        continue;
                    } else {
                        throw new IllegalArgumentException(
                                "Invalid type for capture parameter (must be interface java.lang.foreign.MemorySegment");
                    }
                }
                switch (paramDesc) {
                    case "Ljava/lang/foreign/SegmentAllocator;", "Ljava/lang/foreign/Arena;" -> {
                        if (compilers.allocatorStep instanceof UserSuppliedSegmentAllocatorStep) {
                            throw new IllegalArgumentException(
                                    parameterName(cm, mm, i) + ": multiple Arena/SegmentAllocator parameters are not allowed");
                        }
                        compilers.allocatorStep = new UserSuppliedSegmentAllocatorStep(slot);
                    }
                    case "Lio/smallrye/ffm/ErrnoConsumer;" -> {
                        if (compilers.captureStep == null) {
                            compilers.captureStep = new AllocatedCaptureStep(compilers);
                        }
                        compilers.errno = true;
                        steps.add(new ErrnoConsumerStep(compilers, slot));
                    }
                    case "Lio/smallrye/ffm/LastErrorConsumer;" -> {
                        if (compilers.captureStep == null) {
                            compilers.captureStep = new AllocatedCaptureStep(compilers);
                        }
                        compilers.lastError = true;
                        steps.add(new LastErrorConsumerStep(compilers, slot));
                    }
                    case "Lio/smallrye/ffm/WSALastErrorConsumer;" -> {
                        if (compilers.captureStep == null) {
                            compilers.captureStep = new AllocatedCaptureStep(compilers);
                        }
                        compilers.wsaLastError = true;
                        steps.add(new WSALastErrorConsumerStep(compilers, slot));
                    }
                }
                slot++;
                continue;
            }
            if (paramStructOpt.isPresent()) {
                if (hasExplicitParamAs) {
                    throw new IllegalArgumentException(
                            parameterName(cm, mm, i) + ": @As cannot be used on @Struct/@Union parameter");
                }
                StructModel sm = paramStructOpt.get();
                if (paramTypeUseByValue[i]) {
                    if (out) {
                        throw new IllegalArgumentException(
                                parameterName(cm, mm, i) + ": @Out cannot be used on @ByValue parameter");
                    }
                    if (variadic == i) {
                        steps.add(new VariadicMarkerStep());
                    }
                    steps.add(new ByValueStructArgumentStep(slot, layoutBuilder.layoutDesc(sm), sm.binaryName()));
                } else {
                    if (variadic == i) {
                        steps.add(new VariadicMarkerStep());
                    }
                    boolean inOutDefault = !in && !out;
                    if (inOutDefault) {
                        in = out = true;
                    }
                    if (heap) {
                        steps.add(new OrNullSegmentStep(slot));
                    } else {
                        if (compilers.allocatorStep == null) {
                            compilers.allocatorStep = new OnDemandArenaStep();
                        }
                        steps.add(new SegmentArgumentStep(compilers, slot, in, out, zeroed, true));
                    }
                }
                slot++;
                continue;
            }
            ClassDesc leafParam = leafComponent(paramTypeDesc);
            if (paramTypeDesc.isArray() && registry.find(leafParam).isPresent()) {
                if (arrayRank(paramTypeDesc) > 1) {
                    throw unsupportedParameter(cm, mm, i, "multi-dimensional struct arrays are not supported");
                }
                if (variadic == i) {
                    steps.add(new VariadicMarkerStep());
                }
                boolean inOutDefault = !in && !out;
                if (inOutDefault) {
                    in = out = true;
                }
                if (compilers.allocatorStep == null) {
                    compilers.allocatorStep = new OnDemandArenaStep();
                }
                steps.add(new SegmentArrayArgumentCopyStep(compilers, slot, in, out, zeroed, true));
                slot++;
                continue;
            }
            boolean inOutDefault = !in && !out;
            if (inOutDefault) {
                in = out = true;
            }
            if (variadic == i) {
                steps.add(new VariadicMarkerStep());
            }
            // now examine the native parameter itself
            switch (paramDesc) {
                case "[B", "[C", "[D", "[F", "[I", "[J", "[S" -> {
                    if (heap) {
                        steps.add(new SimpleArgumentStep(paramTypeDesc, asType, slot));
                    } else {
                        if (compilers.allocatorStep == null) {
                            compilers.allocatorStep = new OnDemandArenaStep();
                        }
                        steps.add(new PrimitiveArrayArgumentCopyStep(compilers, paramTypeDesc, slot, in, out,
                                zeroed));
                    }
                }
                case "Ljava/lang/foreign/MemorySegment;" -> {
                    if (heap) {
                        steps.add(new SimpleArgumentStep(paramTypeDesc, asType, slot));
                    } else {
                        if (compilers.allocatorStep == null) {
                            compilers.allocatorStep = new OnDemandArenaStep();
                        }
                        steps.add(new SegmentArgumentStep(compilers, slot, in, out, zeroed, false));
                    }
                }
                case "[Ljava/lang/foreign/MemorySegment;" -> {
                    if (compilers.allocatorStep == null) {
                        compilers.allocatorStep = new OnDemandArenaStep();
                    }
                    steps.add(new SegmentArrayArgumentCopyStep(compilers, slot, in, out, zeroed, false));
                }
                case "[Ljava/lang/String;" -> {
                    if (inOutDefault) {
                        warnings.accept(parameterName(cm, mm, i) + " has neither @In nor @Out, so its elements are"
                                + " passed in and read back after the call. If the function frees or replaces the"
                                + " strings, reading them back can crash the JVM or corrupt memory. Add @In, @Out"
                                + " or both to say how the function uses the array.");
                    }
                    if (compilers.allocatorStep == null) {
                        compilers.allocatorStep = new OnDemandArenaStep();
                    }
                    steps.add(new StringArrayArgumentStep(compilers, slot, charset, in, out, zeroed));
                }
                case "Ljava/lang/String;" -> {
                    if (compilers.allocatorStep == null || compilers.allocatorStep instanceof OnDemandArenaStep) {
                        compilers.allocatorStep = new AlwaysArenaStep();
                    }
                    steps.add(new StringArgumentStep(compilers, slot, charset));
                }
                default -> {
                    if (!isSupportedSimpleType(paramTypeDesc)) {
                        throw unsupportedParameter(cm, mm, i, "it cannot be mapped to a C type");
                    }
                    steps.add(new SimpleArgumentStep(paramTypeDesc, asType, slot));
                }
            }
            slot += TypeKind.from(paramTypeDesc).slotSize();
        }
        if (variadic == -2) {
            steps.add(new VariadicMarkerStep());
        }
        if (retByValue) {
            StructModel retStruct = retStructOpt.orElseThrow();
            if (!(compilers.allocatorStep instanceof UserSuppliedSegmentAllocatorStep)) {
                throw new IllegalArgumentException("Native method " + methodName(cm, mm)
                        + ": returning @ByValue " + typeName(returnType)
                        + " requires an Arena or SegmentAllocator parameter (or use a @Return parameter with void return)");
            }
            DynamicConstantDesc<? extends MemoryLayout> retLayoutDesc = layoutBuilder.layoutDesc(retStruct);
            compilers.groupReturnStep = new UserReturnAllocatorStep(compilers, retLayoutDesc, retStruct.binaryName());
            steps.set(0, new GroupReturnStep(retLayoutDesc, false));
        }
        if (compilers.captureStep != null) {
            if (!(compilers.errno || compilers.lastError || compilers.wsaLastError)) {
                throw new IllegalArgumentException("Native method " + methodName(cm, mm)
                        + ": @Capture requires at least one capture flag or error consumer");
            }
            if (compilers.captureStep instanceof AllocatedCaptureStep
                    && (compilers.allocatorStep == null || compilers.allocatorStep instanceof OnDemandArenaStep)) {
                compilers.allocatorStep = new AlwaysArenaStep();
            }
        }
        if (compilers.allocatorStep != null) {
            steps.add(insertionPoint++, compilers.allocatorStep);
        }
        if (compilers.groupReturnStep != null) {
            steps.add(insertionPoint++, compilers.groupReturnStep);
        }
        if (compilers.captureStep != null) {
            steps.add(insertionPoint++, compilers.captureStep);
        }

        if (!hasReturnParam && !retByValue) {
            if (retStructOpt.isPresent()) {
                StructModel retStruct = retStructOpt.get();
                steps.add(new StructResultStep(layoutBuilder.layoutDesc(retStruct), retStruct.binaryName()));
            } else {
                switch (mtd.returnType().descriptorString()) {
                    case "Ljava/lang/String;" -> steps.add(new StringResultStep(outputCharset));
                    default -> steps.add(new SimpleResultStep(mtd.returnType()));
                }
            }
        }

        steps.addLast(new InvokeStep());

        MethodTypeDesc erasedMtd = eraseNativeMethodType(mtd, registry);
        if (erasedMtd.equals(mtd)) {
            zb.withMethod(mm.methodName().stringValue(), mtd, mm.flags().flagsMask() & ~ACC_NATIVE, mb -> {
                for (MethodElement me : mm.elementList()) {
                    if (me instanceof AccessFlags || me instanceof CodeElement) {
                        // skip it
                    } else {
                        mb.with(me);
                    }
                }
                mb.withCode(cb -> emitNativeMethodBody(cb, mm, mtd, paramCnt, steps));
            });
        } else {
            // Preserve the original signature and annotations for cross-module compilation and ClassPathIndex lookup,
            // poisoning direct untransformed invocation, and emit the erased synthetic bridge for transformed callers.
            String stubMsg = "Native method " + methodName(cm, mm) + " must be invoked from transformed code";
            zb.withMethod(mm.methodName().stringValue(), mtd, mm.flags().flagsMask() & ~ACC_NATIVE, mb -> {
                for (MethodElement me : mm.elementList()) {
                    if (me instanceof AccessFlags || me instanceof CodeElement) {
                        // skip it
                    } else {
                        mb.with(me);
                    }
                }
                mb.withCode(cb -> {
                    cb.new_(CD_UnsupportedOperationException);
                    cb.dup();
                    cb.ldc(stubMsg);
                    cb.invokespecial(CD_UnsupportedOperationException, "<init>",
                            MethodTypeDesc.of(CD_void, CD_String));
                    cb.athrow();
                });
            });
            String bridgeName = erasedBridgeName(mm.methodName().stringValue(), mtd);
            int bridgeFlags = (mm.flags().flagsMask() & ~ACC_NATIVE) | ACC_SYNTHETIC;
            zb.withMethod(bridgeName, erasedMtd, bridgeFlags,
                    mb -> mb.withCode(cb -> emitNativeMethodBody(cb, mm, erasedMtd, paramCnt, steps)));
        }
        return true;
    }

    private static void emitNativeMethodBody(CodeBuilder cb, MethodModel mm, MethodTypeDesc effectiveMtd,
            int paramCnt, List<Step> steps) {
        mm.findAttribute(Attributes.methodParameters()).ifPresent(mpa -> {
            List<MethodParameterInfo> parameters = mpa.parameters();
            int paramSlot;
            if (mm.flags().has(AccessFlag.STATIC)) {
                paramSlot = 0;
            } else {
                ClassDesc thisType = mm.parent().orElseThrow().thisClass().asSymbol();
                cb.localVariable(0, "this", thisType, cb.startLabel(), cb.endLabel());
                paramSlot = 1;
            }
            for (int i = 0, n = Math.min(paramCnt, parameters.size()); i < n; i++) {
                ClassDesc paramType = effectiveMtd.parameterType(i);
                final MethodParameterInfo param = parameters.get(i);
                if (param.name().isPresent()) {
                    cb.localVariable(paramSlot, param.name().get().stringValue(), paramType, cb.startLabel(),
                            cb.endLabel());
                }
                paramSlot += TypeKind.from(paramType).slotSize();
            }
        });
        steps.getFirst().call(cb, steps, 0);
    }

    static String erasedBridgeName(String name, MethodTypeDesc originalMtd) {
        long h = 0xcbf29ce484222325L;
        String desc = originalMtd.descriptorString();
        for (int i = 0; i < desc.length(); i++) {
            h ^= desc.charAt(i);
            h *= 0x100000001b3L;
        }
        return name + "$ffm$" + Long.toHexString(h);
    }

    private static MethodTypeDesc eraseNativeMethodType(MethodTypeDesc mtd, StructRegistry registry) {
        ClassDesc ret = eraseStructType(mtd.returnType(), registry);
        List<ClassDesc> params = new ArrayList<>(mtd.parameterCount());
        boolean changed = !ret.equals(mtd.returnType());
        for (int i = 0; i < mtd.parameterCount(); i++) {
            ClassDesc p = mtd.parameterType(i);
            ClassDesc ep = eraseStructType(p, registry);
            if (!ep.equals(p)) {
                changed = true;
            }
            params.add(ep);
        }
        return changed ? MethodTypeDesc.of(ret, params) : mtd;
    }

    private static ClassDesc eraseStructType(ClassDesc desc, StructRegistry registry) {
        ClassDesc leaf = leafComponent(desc);
        if (leaf.isClassOrInterface() && registry.find(leaf).isPresent()) {
            int rank = arrayRank(desc);
            return rank == 0 ? CD_MemorySegment : CD_MemorySegment.arrayType(rank);
        }
        return desc;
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

    private static boolean isLeafTypePath(final List<TypeAnnotation.TypePathComponent> path) {
        for (TypeAnnotation.TypePathComponent comp : path) {
            if (comp.typePathKind() != TypeAnnotation.TypePathComponent.Kind.INNER_TYPE) {
                return false;
            }
        }
        return true;
    }

    private static String readAsEnumName(final Annotation annotation) {
        for (AnnotationElement element : annotation.elements()) {
            if (element.name().stringValue().equals("value")
                    && element.value() instanceof AnnotationValue.OfEnum oe) {
                return oe.constantName().stringValue();
            }
        }
        return null;
    }

    private static List<String> readLibAnnotation(final Annotation annotation) {
        String val = null;
        for (AnnotationElement element : annotation.elements()) {
            AnnotationValue value = element.value();
            switch (element.name().stringValue()) {
                case "value" -> {
                    if (value instanceof AnnotationValue.OfString os) {
                        val = os.stringValue();
                    }
                }
            }
        }
        return val == null ? List.of() : List.of(val);
    }

    private static List<String> readLibListAnnotation(final Annotation annotation) {
        List<String> libs = List.of();
        for (AnnotationElement element : annotation.elements()) {
            AnnotationValue value = element.value();
            switch (element.name().stringValue()) {
                case "value" -> {
                    if (value instanceof AnnotationValue.OfArray oa) {
                        libs = new ArrayList<>(oa.values().size());
                        for (AnnotationValue subValue : oa.values()) {
                            if (subValue instanceof AnnotationValue.OfAnnotation oa2) {
                                Annotation subAnnotation = oa2.annotation();
                                switch (subAnnotation.className().stringValue()) {
                                    case "Lio/smallrye/ffm/Lib;" -> libs.addAll(readLibAnnotation(subAnnotation));
                                }
                            }
                        }
                    }
                }
            }
        }
        return List.copyOf(libs);
    }

    /**
     * {@return {@code true} if the type can be passed as a plain value}
     * Primitive types are converted by the downcall bootstrap.
     * Arrays and JDK types other than those handled explicitly cannot be mapped,
     * while other reference types may implement {@code NativeIntValued}, which is checked at link time.
     *
     * @param type the parameter or return type (must not be {@code null})
     */
    private static boolean isSupportedSimpleType(ClassDesc type) {
        if (type.isPrimitive()) {
            return true;
        }
        if (type.isArray()) {
            return false;
        }
        String desc = type.descriptorString();
        return !(desc.startsWith("Ljava/") || desc.startsWith("Ljavax/") || desc.startsWith("Ljdk/"));
    }

    /**
     * {@return {@code true} if the type can be returned by a native method}
     *
     * @param type the return type (must not be {@code null})
     */
    private static boolean isSupportedReturnType(ClassDesc type) {
        return switch (type.descriptorString()) {
            case "Ljava/lang/foreign/MemorySegment;", "Ljava/lang/String;" -> true;
            default -> isSupportedSimpleType(type);
        };
    }

    /**
     * {@return the exception which rejects a parameter}
     *
     * @param cm the class model (must not be {@code null})
     * @param mm the native method (must not be {@code null})
     * @param index the parameter index
     * @param reason the reason why the parameter is rejected (must not be {@code null})
     */
    private static IllegalArgumentException unsupportedParameter(ClassModel cm, MethodModel mm, int index, String reason) {
        return new IllegalArgumentException(parameterName(cm, mm, index) + " of type "
                + typeName(mm.methodTypeSymbol().parameterType(index)) + " is not supported: " + reason);
    }

    /**
     * {@return the description of a parameter for messages, like {@code Native method org.example.Natives.f: parameter 0 (v)}}
     * The name is only present if the class was compiled with {@code -parameters}.
     *
     * @param cm the class model (must not be {@code null})
     * @param mm the native method (must not be {@code null})
     * @param index the parameter index
     */
    private static String parameterName(ClassModel cm, MethodModel mm, int index) {
        String name = mm.findAttribute(Attributes.methodParameters())
                .flatMap(mpa -> index < mpa.parameters().size() ? mpa.parameters().get(index).name() : Optional.empty())
                .map(n -> " (" + n.stringValue() + ")")
                .orElse("");
        return "Native method " + methodName(cm, mm) + ": parameter " + index + name;
    }

    /**
     * {@return the fully qualified name of a method, like {@code org.example.Natives.f}}
     *
     * @param cm the class model (must not be {@code null})
     * @param mm the method (must not be {@code null})
     */
    private static String methodName(ClassModel cm, MethodModel mm) {
        return cm.thisClass().asInternalName().replace('/', '.') + "." + mm.methodName().stringValue();
    }

    /**
     * {@return the Java source name of a type, like {@code java.lang.String[]}}
     *
     * @param type the type (must not be {@code null})
     */
    private static String typeName(ClassDesc type) {
        if (type.isArray()) {
            return typeName(type.componentType()) + "[]";
        } else if (type.isPrimitive() || type.packageName().isEmpty()) {
            return type.displayName();
        } else {
            return type.packageName() + "." + type.displayName();
        }
    }

    private static boolean isNonNativeParameter(String paramDesc) {
        return switch (paramDesc) {
            case "Ljava/lang/foreign/SegmentAllocator;", "Ljava/lang/foreign/Arena;",
                    "Lio/smallrye/ffm/ErrnoConsumer;", "Lio/smallrye/ffm/LastErrorConsumer;",
                    "Lio/smallrye/ffm/WSALastErrorConsumer;" ->
                true;
            default -> false;
        };
    }

    private static IllegalArgumentException firstDispatchArgViolation() {
        return new IllegalArgumentException("First argument of @Dispatch must be the function pointer with no annotations");
    }

    private static String defaultAsType(final ClassDesc classDesc) {
        return switch (classDesc.descriptorString()) {
            case "B" -> "s8";
            case "C" -> "u16";
            case "D" -> "f64";
            case "F" -> "f32";
            case "J" -> "s64";
            case "S" -> "s16";
            case "Z" -> "stdc_bool";
            case "Ljava/lang/foreign/MemorySegment;", "[B", "[C", "[D", "[F", "[I", "[J", "[S", "Ljava/lang/String;" -> "ptr";
            default -> "s32";
        };
    }

    private static final ClassDesc CD_UnsupportedOperationException = ClassDesc
            .of(UnsupportedOperationException.class.getName());
    private static final ClassDesc CD_Arena = ClassDesc.of(Arena.class.getName());
    private static final ClassDesc CD_Bootstraps = ClassDesc.of("io.smallrye.ffm.Bootstraps");
    private static final ClassDesc CD_Charset = ClassDesc.of(Charset.class.getName());
    private static final ClassDesc CD_Errno = ClassDesc.of("io.smallrye.ffm.Errno");
    private static final ClassDesc CD_ErrnoConsumer = ClassDesc.of("io.smallrye.ffm.ErrnoConsumer");
    private static final ClassDesc CD_LastErrorConsumer = ClassDesc.of("io.smallrye.ffm.LastErrorConsumer");
    private static final ClassDesc CD_Linker_Option = ClassDesc.of(Linker.Option.class.getName());
    private static final ClassDesc CD_MemoryLayout = ClassDesc.of(MemoryLayout.class.getName());
    private static final ClassDesc CD_MemorySegment = ClassDesc.of(MemorySegment.class.getName());
    private static final ClassDesc CD_StandardCharsets = ClassDesc.of("java.nio.charset.StandardCharsets");
    private static final ClassDesc CD_SegmentAllocator = ClassDesc.of(SegmentAllocator.class.getName());
    private static final ClassDesc CD_StructLayout = ClassDesc.of(StructLayout.class.getName());
    private static final ClassDesc CD_SymbolLookup = ClassDesc.of(SymbolLookup.class.getName());
    private static final ClassDesc CD_ValueLayout = ClassDesc.of(ValueLayout.class.getName());
    private static final ClassDesc CD_ValueLayout_OfByte = ClassDesc.of(ValueLayout.OfByte.class.getName());
    private static final ClassDesc CD_ValueLayout_OfChar = ClassDesc.of(ValueLayout.OfChar.class.getName());
    private static final ClassDesc CD_ValueLayout_OfDouble = ClassDesc.of(ValueLayout.OfDouble.class.getName());
    private static final ClassDesc CD_ValueLayout_OfFloat = ClassDesc.of(ValueLayout.OfFloat.class.getName());
    private static final ClassDesc CD_ValueLayout_OfInt = ClassDesc.of(ValueLayout.OfInt.class.getName());
    private static final ClassDesc CD_ValueLayout_OfLong = ClassDesc.of(ValueLayout.OfLong.class.getName());
    private static final ClassDesc CD_ValueLayout_OfShort = ClassDesc.of(ValueLayout.OfShort.class.getName());
    private static final ClassDesc CD_ValueLayout_OfBoolean = ClassDesc.of(ValueLayout.OfBoolean.class.getName());
    private static final ClassDesc CD_AddressLayout = ClassDesc.of("java.lang.foreign.AddressLayout");
    private static final ClassDesc CD_MemorySegmentArray = CD_MemorySegment.arrayType();
    private static final ClassDesc CD_WSALastErrorConsumer = ClassDesc.of("io.smallrye.ffm.WSALastErrorConsumer");

    static final DirectMethodHandleDesc CD_Bootstraps_autoArena = ofConstantBootstrap(
            CD_Bootstraps,
            "autoArena",
            CD_Arena);
    private static final DirectMethodHandleDesc CD_Bootstraps_callStateHandle = ofConstantBootstrap(
            CD_Bootstraps,
            "callStateHandle",
            CD_VarHandle);
    private static final DirectMethodHandleDesc CD_Bootstraps_charset = ofConstantBootstrap(
            CD_Bootstraps,
            "charset",
            CD_Charset);
    private static final DirectMethodHandleDesc CD_Bootstraps_defaultLookup = ofConstantBootstrap(
            CD_Bootstraps,
            "defaultLookup",
            CD_SymbolLookup,
            CD_SymbolLookup);
    private static final DirectMethodHandleDesc CD_Bootstraps_downcall = ofCallsiteBootstrap(
            CD_Bootstraps,
            "downcall",
            CD_CallSite);
    private static final DirectMethodHandleDesc CD_Bootstraps_downcall_groups = ofCallsiteBootstrap(
            CD_Bootstraps,
            "downcall",
            CD_CallSite,
            CD_MemoryLayout.arrayType());
    private static final DirectMethodHandleDesc CD_Bootstraps_emptySymbolLookup = ofConstantBootstrap(
            CD_Bootstraps,
            "emptySymbolLookup",
            CD_SymbolLookup);
    private static final DirectMethodHandleDesc CD_Bootstraps_libraryLookup = ofConstantBootstrap(
            CD_Bootstraps,
            "libraryLookup",
            CD_SymbolLookup,
            CD_String,
            CD_Arena,
            CD_SymbolLookup);
    private static final DirectMethodHandleDesc CD_Bootstraps_linkSymbol = ofCallsiteBootstrap(
            CD_Bootstraps,
            "linkSymbol",
            CD_CallSite,
            CD_SymbolLookup);
    private static final DirectMethodHandleDesc CD_Bootstraps_loaderLookup = ofConstantBootstrap(
            CD_Bootstraps,
            "loaderLookup",
            CD_SymbolLookup,
            CD_SymbolLookup);

    private static final DynamicConstantDesc<VarHandle> DCD_errno_VarHandle = DynamicConstantDesc.ofNamed(
            CD_Bootstraps_callStateHandle,
            "errno",
            CD_VarHandle);
    private static final DynamicConstantDesc<VarHandle> DCD_LastError_VarHandle = DynamicConstantDesc.ofNamed(
            CD_Bootstraps_callStateHandle,
            "GetLastError",
            CD_VarHandle);
    private static final DynamicConstantDesc<VarHandle> DCD_WSALastError_VarHandle = DynamicConstantDesc.ofNamed(
            CD_Bootstraps_callStateHandle,
            "WSAGetLastError",
            CD_VarHandle);
    private static final DynamicConstantDesc<SymbolLookup> DCD_Bootstraps_emptySymbolLookup = DynamicConstantDesc.ofNamed(
            CD_Bootstraps_emptySymbolLookup,
            "_",
            CD_SymbolLookup);
    private static final DynamicConstantDesc<Arena> DCD_Bootstraps_autoArena = DynamicConstantDesc.ofNamed(
            CD_Bootstraps_autoArena,
            "_",
            CD_Arena);

    static String valueLayoutName(ClassDesc primType) {
        return switch (primType.descriptorString().charAt(0)) {
            case 'B' -> "JAVA_BYTE";
            case 'C' -> "JAVA_CHAR";
            case 'D' -> "JAVA_DOUBLE";
            case 'F' -> "JAVA_FLOAT";
            case 'I' -> "JAVA_INT";
            case 'J' -> "JAVA_LONG";
            case 'S' -> "JAVA_SHORT";
            case 'Z' -> "JAVA_BOOLEAN";
            default -> throw new IllegalStateException();
        };
    }

    static ClassDesc valueLayoutType(ClassDesc primType) {
        return switch (primType.descriptorString().charAt(0)) {
            case 'B' -> CD_ValueLayout_OfByte;
            case 'C' -> CD_ValueLayout_OfChar;
            case 'D' -> CD_ValueLayout_OfDouble;
            case 'F' -> CD_ValueLayout_OfFloat;
            case 'I' -> CD_ValueLayout_OfInt;
            case 'J' -> CD_ValueLayout_OfLong;
            case 'S' -> CD_ValueLayout_OfShort;
            case 'Z' -> CD_ValueLayout_OfBoolean;
            default -> throw new IllegalStateException();
        };
    }

    static final class Compilers {
        AllocatorStep allocatorStep;
        Step groupReturnStep;
        CaptureStep captureStep;
        boolean errno = false;
        boolean lastError = false;
        boolean wsaLastError = false;
    }

    abstract static class Step {
        Step() {
        }

        void setUpDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            int next = index + 1;
            steps.get(next).setUpDesc(steps, next, sb);
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            int next = index + 1;
            steps.get(next).addParamDesc(steps, next, sb);
        }

        void setReturnDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            int next = index + 1;
            steps.get(next).setReturnDesc(steps, next, sb);
        }

        /**
         * {@return the return type of the downcall method}
         */
        ClassDesc getReturnType(final List<Step> steps, final int index) {
            int next = index + 1;
            return steps.get(next).getReturnType(steps, next);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            int next = index + 1;
            steps.get(next).addDowncallArgsDescs(steps, next, descs);
        }

        void addParamGroupLayouts(final List<Step> steps, final int index, final List<ConstantDesc> layouts) {
            int next = index + 1;
            steps.get(next).addParamGroupLayouts(steps, next, layouts);
        }

        void addReturnGroupLayouts(final List<Step> steps, final int index, final List<ConstantDesc> layouts) {
            int next = index + 1;
            steps.get(next).addReturnGroupLayouts(steps, next, layouts);
        }

        void call(CodeBuilder cb, final List<Step> steps, final int index) {
            int next = index + 1;
            steps.get(next).call(cb, steps, next);
        }
    }

    static final class ResolvedSymbolStep extends Step {
        private final String name;
        private final List<String> libs;

        ResolvedSymbolStep(final String name, final List<String> libs) {
            this.name = name;
            this.libs = libs;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            // the function pointer
            descs.add(CD_MemorySegment);
            // remaining arguments
            super.addDowncallArgsDescs(steps, index, descs);
        }

        /**
         * Recursively build up the symbol lookup to use for this method.
         * Note that if two methods use the same symbol lookup sequence, they should end up collapsing to a single constant.
         *
         * @param index the list index (0 <= n <= libs.size())
         * @return the outermost constant
         */
        DynamicConstantDesc<SymbolLookup> buildSymbolLookup(int index) {
            if (index == libs.size()) {
                // no more lib specs, next is "empty"
                return DCD_Bootstraps_emptySymbolLookup;
            }
            // else recurse first, then wrap
            DynamicConstantDesc<SymbolLookup> next = buildSymbolLookup(index + 1);
            String val = libs.get(index);
            return switch (val) {
                case "<<SYSTEM>>" -> DynamicConstantDesc.ofNamed(
                        CD_Bootstraps_defaultLookup,
                        "_",
                        CD_SymbolLookup,
                        next);
                case "<<LOADER>>" -> DynamicConstantDesc.ofNamed(
                        CD_Bootstraps_loaderLookup,
                        "_",
                        CD_SymbolLookup,
                        next);
                default -> DynamicConstantDesc.ofNamed(
                        CD_Bootstraps_libraryLookup,
                        "_",
                        CD_SymbolLookup,
                        val,
                        DCD_Bootstraps_autoArena,
                        next);
            };
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            // get the resolved symbol before anything else (throws an exception if unresolved)
            cb.invokedynamic(DynamicCallSiteDesc.of(
                    CD_Bootstraps_linkSymbol,
                    name,
                    MethodTypeDesc.of(CD_MemorySegment),
                    buildSymbolLookup(0)));
            super.call(cb, steps, index);
        }
    }

    static final class UserSymbolStep extends Step {
        private final int slot;

        UserSymbolStep(final int slot) {
            this.slot = slot;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            // the function pointer
            descs.add(CD_MemorySegment);
            // remaining arguments
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.aload(slot);
            super.call(cb, steps, index);
        }
    }

    static final class ReturnStep extends Step {
        private final String asType;

        ReturnStep(final String asType) {
            this.asType = asType;
        }

        void setReturnDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append(asTypeToDesc(asType));
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            // return the result
            cb.return_(TypeKind.from(super.getReturnType(steps, index)));
        }
    }

    private static String asTypeToDesc(final String asType) {
        return switch (asType) {
            case "stdc_char" -> "c";
            case "stdc_signed_char" -> "sc";
            case "stdc_unsigned_char" -> "uc";
            case "stdc_short" -> "ss";
            case "stdc_unsigned_short" -> "us";
            case "stdc_int" -> "si";
            case "stdc_unsigned_int" -> "ui";
            case "stdc_long" -> "sl";
            case "stdc_unsigned_long" -> "ul";
            case "stdc_long_long", "s64", "off_t" -> "sJ";
            case "stdc_unsigned_long_long", "u64" -> "uJ";
            case "stdc_bool" -> "Z";
            case "stdc_wchar_t" -> "w";
            case "s8" -> "sB";
            case "s16" -> "sS";
            case "s32" -> "sI";
            case "u8" -> "uB";
            case "u16" -> "uS";
            case "u32" -> "uI";
            case "f32" -> "F";
            case "f64" -> "D";
            case "intptr", "ssize_t" -> "s*";
            case "uintptr", "size_t" -> "u*";
            case "ptr" -> "*";
            case "void_" -> "V";
            default -> throw new IllegalStateException();
        };
    }

    static final class CriticalStep extends Step {
        private final boolean heap;

        CriticalStep(final boolean heap) {
            this.heap = heap;
        }

        void setUpDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append(heap ? 'R' : 'r');
            super.setUpDesc(steps, index, sb);
        }
    }

    /**
     * Marks the start of the variadic arguments in the downcall descriptor; it contributes no argument of its own.
     */
    static final class VariadicMarkerStep extends Step {
        VariadicMarkerStep() {
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('~');
            super.addParamDesc(steps, index, sb);
        }
    }

    static final class InvokeStep extends Step {

        InvokeStep() {
        }

        void setUpDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('(');
            steps.getFirst().addParamDesc(steps, 0, sb);
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append(')');
            steps.getFirst().setReturnDesc(steps, 0, sb);
        }

        void setReturnDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('V');
        }

        ClassDesc getReturnType(final List<Step> steps, final int index) {
            return CD_void;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            // no operation
        }

        void addParamGroupLayouts(final List<Step> steps, final int index, final List<ConstantDesc> layouts) {
            // no operation
        }

        void addReturnGroupLayouts(final List<Step> steps, final int index, final List<ConstantDesc> layouts) {
            // no operation
        }

        public void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            // get the downcall descriptor
            List<ClassDesc> downcallDescs = new ArrayList<>(steps.size());
            steps.getFirst().addDowncallArgsDescs(steps, 0, downcallDescs);
            StringBuilder descBuilder = new StringBuilder(64);
            steps.getFirst().setUpDesc(steps, 0, descBuilder);
            ClassDesc returnType = steps.getFirst().getReturnType(steps, 0);
            MethodTypeDesc downcallDesc = MethodTypeDesc.of(returnType, downcallDescs);
            List<ConstantDesc> groupLayouts = new ArrayList<>();
            steps.getFirst().addParamGroupLayouts(steps, 0, groupLayouts);
            steps.getFirst().addReturnGroupLayouts(steps, 0, groupLayouts);
            // do not call super (we are the end)
            // write the actual call
            if (groupLayouts.isEmpty()) {
                b0.invokedynamic(DynamicCallSiteDesc.of(
                        CD_Bootstraps_downcall,
                        descBuilder.toString(),
                        downcallDesc));
            } else {
                b0.invokedynamic(DynamicCallSiteDesc.of(
                        CD_Bootstraps_downcall_groups,
                        descBuilder.toString(),
                        downcallDesc,
                        groupLayouts.toArray(ConstantDesc[]::new)));
            }
        }
    }

    static final class GroupReturnStep extends Step {
        private final DynamicConstantDesc<? extends MemoryLayout> layoutDesc;
        private final boolean voidReturn;

        GroupReturnStep(final DynamicConstantDesc<? extends MemoryLayout> layoutDesc, final boolean voidReturn) {
            this.layoutDesc = layoutDesc;
            this.voidReturn = voidReturn;
        }

        void setReturnDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('G');
        }

        ClassDesc getReturnType(final List<Step> steps, final int index) {
            return voidReturn ? CD_void : CD_MemorySegment;
        }

        void addReturnGroupLayouts(final List<Step> steps, final int index, final List<ConstantDesc> layouts) {
            layouts.add(layoutDesc);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            cb.return_(voidReturn ? TypeKind.VOID : TypeKind.REFERENCE);
        }
    }

    static final class UserReturnAllocatorStep extends Step {
        private final Compilers compilers;
        private final DynamicConstantDesc<? extends MemoryLayout> layoutDesc;
        private final String typeName;

        UserReturnAllocatorStep(final Compilers compilers,
                final DynamicConstantDesc<? extends MemoryLayout> layoutDesc, final String typeName) {
            this.compilers = compilers;
            this.layoutDesc = layoutDesc;
            this.typeName = typeName;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_SegmentAllocator);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.loadConstant(layoutDesc);
            cb.ldc(typeName);
            cb.invokestatic(CD_Bootstraps, "requireLayout",
                    MethodTypeDesc.of(CD_MemoryLayout, CD_MemoryLayout, CD_String));
            cb.pop();
            compilers.allocatorStep.loadAllocator(cb);
            super.call(cb, steps, index);
        }
    }

    static final class ReturnStructStep extends Step {
        private final Compilers compilers;
        private final int slot;
        private final DynamicConstantDesc<? extends MemoryLayout> layoutDesc;
        private final String typeName;

        ReturnStructStep(final Compilers compilers, final int slot,
                final DynamicConstantDesc<? extends MemoryLayout> layoutDesc, final String typeName) {
            this.compilers = compilers;
            this.slot = slot;
            this.layoutDesc = layoutDesc;
            this.typeName = typeName;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_SegmentAllocator);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.block(b0 -> {
                b0.aload(slot);
                b0.loadConstant(layoutDesc);
                b0.ldc(typeName);
                b0.invokestatic(CD_Bootstraps, "validateReturnBuffer",
                        MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment, CD_MemoryLayout, CD_String));
                b0.pop();

                int tempSlot = b0.allocateLocal(TypeKind.REFERENCE);
                b0.localVariable(tempSlot, "retTemp" + slot, CD_MemorySegment, b0.newBoundLabel(), b0.endLabel());
                b0.aconst_null();
                b0.astore(tempSlot);

                int isNativeSlot = b0.allocateLocal(TypeKind.BOOLEAN);
                b0.localVariable(isNativeSlot, "retIsNative" + slot, CD_boolean, b0.newBoundLabel(), b0.endLabel());
                b0.aload(slot);
                b0.invokeinterface(CD_MemorySegment, "isNative", MethodTypeDesc.of(CD_boolean));
                b0.dup();
                b0.istore(isNativeSlot);
                b0.ifThenElse(b1 -> {
                    b1.aload(slot);
                }, b1 -> {
                    compilers.allocatorStep.loadAllocator(b1);
                    b1.loadConstant(layoutDesc);
                    b1.invokeinterface(CD_SegmentAllocator, "allocate",
                            MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout));
                    b1.dup();
                    b1.astore(tempSlot);
                });
                b0.invokestatic(CD_SegmentAllocator, "prefixAllocator",
                        MethodTypeDesc.of(CD_SegmentAllocator, CD_MemorySegment), true);
                super.call(b0, steps, index);
                b0.iload(isNativeSlot);
                b0.ifThen(Opcode.IFEQ, b1 -> {
                    b1.aload(tempSlot);
                    b1.lconst_0();
                    b1.aload(slot);
                    b1.lconst_0();
                    b1.loadConstant(layoutDesc);
                    b1.invokeinterface(CD_MemoryLayout, "byteSize", MethodTypeDesc.of(CD_long));
                    b1.invokestatic(CD_MemorySegment, "copy", MethodTypeDesc.of(
                            CD_void, CD_MemorySegment, CD_long, CD_MemorySegment, CD_long, CD_long), true);
                });
            });
        }
    }

    static final class ByValueStructArgumentStep extends Step {
        private final int slot;
        private final DynamicConstantDesc<? extends MemoryLayout> layoutDesc;
        private final String typeName;

        ByValueStructArgumentStep(final int slot,
                final DynamicConstantDesc<? extends MemoryLayout> layoutDesc, final String typeName) {
            this.slot = slot;
            this.layoutDesc = layoutDesc;
            this.typeName = typeName;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('G');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void addParamGroupLayouts(final List<Step> steps, final int index, final List<ConstantDesc> layouts) {
            layouts.add(layoutDesc);
            super.addParamGroupLayouts(steps, index, layouts);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.loadConstant(layoutDesc);
            cb.ldc(typeName);
            cb.invokestatic(CD_Bootstraps, "requireLayout",
                    MethodTypeDesc.of(CD_MemoryLayout, CD_MemoryLayout, CD_String));
            cb.pop();
            cb.aload(slot);
            super.call(cb, steps, index);
        }
    }

    static final class OrNullSegmentStep extends Step {
        private final int slot;

        OrNullSegmentStep(final int slot) {
            this.slot = slot;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('*');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.aload(slot);
            cb.invokestatic(CD_Bootstraps, "orNullSegment",
                    MethodTypeDesc.of(CD_MemorySegment, CD_MemorySegment));
            super.call(cb, steps, index);
        }
    }

    static abstract class AllocatorStep extends Step {
        AllocatorStep() {
        }

        abstract void loadAllocator(CodeBuilder cb);

        boolean isZeroInitializing() {
            return false;
        }
    }

    static abstract class ArenaStep extends AllocatorStep {
        int slot = -1;

        ArenaStep() {
        }

        boolean isZeroInitializing() {
            // Arena.ofConfined() always allocates zero-initialized memory
            return true;
        }

        /**
         * Set up the arena.
         * The arena should be pushed on to the stack.
         *
         * @param cb the code builder (must not be {@code null})
         */
        void setupArena(final CodeBuilder cb) {
            cb.invokestatic(CD_Arena, "ofConfined", MethodTypeDesc.of(CD_Arena), true);
        }

        /**
         * Release the arena.
         *
         * @param cb the code builder (must not be {@code null})
         */
        void releaseArena(final CodeBuilder cb) {
            // free our arena
            cb.aload(slot);
            cb.invokeinterface(CD_Arena, "close", MethodTypeDesc.of(CD_void));
        }

        void loadAllocator(final CodeBuilder cb) {
            cb.aload(slot);
        }

        public void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            slot = b0.allocateLocal(TypeKind.REFERENCE);
            b0.localVariable(slot, "arena", CD_Arena, b0.newBoundLabel(), b0.endLabel());
            setupArena(b0);
            b0.astore(slot);
            b0.trying(b1 -> super.call(b1, steps, index), c1 -> c1.catchingAll(b2 -> {
                int ex = b2.allocateLocal(TypeKind.REFERENCE);
                b2.localVariable(ex, "ex" + slot, CD_Throwable, b2.newBoundLabel(), b2.endLabel());
                b2.astore(ex);
                b2.trying(this::releaseArena, c3 -> c3.catchingAll(b4 -> {
                    b4.aload(ex);
                    b4.swap();
                    b4.invokevirtual(CD_Throwable, "addSuppressed", MethodTypeDesc.of(CD_void, CD_Throwable));
                }));
                b2.aload(ex);
                b2.athrow();
            }));
            releaseArena(b0);
        }
    }

    static final class OnDemandArenaStep extends ArenaStep {
        OnDemandArenaStep() {
        }

        void setupArena(final CodeBuilder b0) {
            b0.aconst_null();
        }

        void releaseArena(final CodeBuilder b0) {
            b0.aload(slot);
            b0.ifThen(Opcode.IFNONNULL, super::releaseArena);
        }

        void loadAllocator(final CodeBuilder b0) {
            b0.aload(slot);
            b0.dup();
            b0.ifThen(Opcode.IFNULL, b1 -> {
                b1.pop();
                super.setupArena(b1);
                b1.astore(slot);
                b1.aload(slot);
            });
        }
    }

    static final class AlwaysArenaStep extends ArenaStep {
        AlwaysArenaStep() {
        }
    }

    static final class UserSuppliedSegmentAllocatorStep extends AllocatorStep {
        private final int slot;

        UserSuppliedSegmentAllocatorStep(final int slot) {
            this.slot = slot;
        }

        void loadAllocator(final CodeBuilder cb) {
            cb.aload(slot);
        }
    }

    static abstract class CaptureStep extends Step {
        final Compilers compilers;

        CaptureStep(final Compilers compilers) {
            this.compilers = compilers;
        }

        void setUpDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            if (compilers.errno) {
                sb.append('e');
            }
            if (compilers.lastError) {
                sb.append('E');
            }
            if (compilers.wsaLastError) {
                sb.append('W');
            }
            super.setUpDesc(steps, index, sb);
        }

        abstract int captureSlot();
    }

    static final class UserProvidedCaptureStep extends CaptureStep {
        private final int slot;

        UserProvidedCaptureStep(final Compilers compilers, final int slot) {
            super(compilers);
            this.slot = slot;
        }

        int captureSlot() {
            return slot;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.aload(slot);
            super.call(cb, steps, index);
        }
    }

    static final class AllocatedCaptureStep extends CaptureStep {
        private int slot = -1;

        AllocatedCaptureStep(final Compilers compilers) {
            super(compilers);
        }

        int captureSlot() {
            return slot;
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            slot = cb.allocateLocal(TypeKind.REFERENCE);
            cb.localVariable(slot, "capture", CD_MemorySegment, cb.newBoundLabel(), cb.endLabel());
            compilers.allocatorStep.loadAllocator(cb);
            cb.invokestatic(CD_Linker_Option, "captureStateLayout", MethodTypeDesc.of(CD_StructLayout), true);
            cb.invokeinterface(CD_SegmentAllocator, "allocate", MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout));
            cb.dup();
            cb.astore(slot);
            super.call(cb, steps, index);
        }
    }

    static final class ErrnoConsumerStep extends Step {
        private final Compilers compilers;
        private final int slot;

        ErrnoConsumerStep(final Compilers compilers, final int slot) {
            this.compilers = compilers;
            this.slot = slot;
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            cb.aload(slot);
            cb.loadConstant(DCD_errno_VarHandle);
            cb.aload(compilers.captureStep.captureSlot());
            cb.lconst_0();
            cb.invokevirtual(CD_VarHandle, "get", MethodTypeDesc.of(CD_int, CD_MemorySegment, CD_long));
            cb.invokestatic(CD_Errno, "ofNativeValue", MethodTypeDesc.of(CD_Errno, CD_int));
            cb.invokeinterface(CD_ErrnoConsumer, "accept", MethodTypeDesc.of(CD_void, CD_Errno));
        }
    }

    static final class LastErrorConsumerStep extends Step {
        private final Compilers compilers;
        private final int slot;

        LastErrorConsumerStep(final Compilers compilers, final int slot) {
            this.compilers = compilers;
            this.slot = slot;
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            cb.aload(slot);
            cb.loadConstant(DCD_LastError_VarHandle);
            cb.aload(compilers.captureStep.captureSlot());
            cb.lconst_0();
            cb.invokevirtual(CD_VarHandle, "get", MethodTypeDesc.of(CD_int, CD_MemorySegment, CD_long));
            cb.invokeinterface(CD_LastErrorConsumer, "accept", MethodTypeDesc.of(CD_void, CD_int));
        }
    }

    static final class WSALastErrorConsumerStep extends Step {
        private final Compilers compilers;
        private final int slot;

        WSALastErrorConsumerStep(final Compilers compilers, final int slot) {
            this.compilers = compilers;
            this.slot = slot;
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            cb.aload(slot);
            cb.loadConstant(DCD_WSALastError_VarHandle);
            cb.aload(compilers.captureStep.captureSlot());
            cb.lconst_0();
            cb.invokevirtual(CD_VarHandle, "get", MethodTypeDesc.of(CD_int, CD_MemorySegment, CD_long));
            cb.invokeinterface(CD_WSALastErrorConsumer, "accept", MethodTypeDesc.of(CD_void, CD_int));
        }
    }

    static final class SimpleArgumentStep extends Step {
        private final ClassDesc paramDesc;
        private final String asType;
        private final int slot;

        SimpleArgumentStep(final ClassDesc paramDesc, final String asType, final int slot) {
            this.paramDesc = paramDesc;
            this.asType = asType;
            this.slot = slot;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append(asTypeToDesc(asType));
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(paramDesc);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            b0.loadLocal(TypeKind.from(paramDesc), slot);
            super.call(b0, steps, index);
        }
    }

    static void maybeZeroFill(final CodeBuilder cb, final Compilers compilers, final boolean zeroed) {
        if (zeroed && !compilers.allocatorStep.isZeroInitializing()) {
            cb.iconst_0();
            cb.invokeinterface(CD_MemorySegment, "fill", MethodTypeDesc.of(CD_MemorySegment, CD_byte));
        }
    }

    static final class SegmentArgumentStep extends Step {
        private final Compilers compilers;
        private final int slot;
        private final boolean in, out, zeroed, allowNull;

        SegmentArgumentStep(final Compilers compilers, final int slot, final boolean in, final boolean out,
                final boolean zeroed, final boolean allowNull) {
            this.compilers = compilers;
            this.slot = slot;
            this.in = in;
            this.out = out;
            this.zeroed = zeroed;
            this.allowNull = allowNull;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('*');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        private void emitNativeOrHeap(final CodeBuilder b, final int temp, final int size, final int isNative) {
            b.aload(slot);
            b.invokeinterface(CD_MemorySegment, "isNative", MethodTypeDesc.of(CD_boolean));
            if (out) {
                // save for later
                b.dup();
                b.istore(isNative);
            }
            b.ifThenElse(b1 -> {
                // buffer is native (including MemorySegment.NULL); just load it
                b1.aload(slot);
            }, b1 -> {
                // buffer is heap; allocate temp buf and copy to it
                compilers.allocatorStep.loadAllocator(b1);
                b1.aload(slot);
                b1.invokeinterface(CD_MemorySegment, "byteSize", MethodTypeDesc.of(CD_long));
                b1.dup2();
                b1.lstore(size);
                b1.invokeinterface(CD_SegmentAllocator, "allocate", MethodTypeDesc.of(CD_MemorySegment, CD_long));
                if (in) {
                    b1.astore(temp);
                    // copy the data into the temporary segment
                    b1.aload(slot);
                    b1.lconst_0();
                    b1.aload(temp);
                    b1.lconst_0();
                    b1.lload(size);
                    b1.invokestatic(CD_MemorySegment, "copy", MethodTypeDesc.of(
                            CD_void,
                            CD_MemorySegment,
                            CD_long,
                            CD_MemorySegment,
                            CD_long,
                            CD_long), true);
                    b1.aload(temp);
                } else {
                    maybeZeroFill(b1, compilers, zeroed);
                    b1.dup();
                    b1.astore(temp);
                }
            });
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.block(b0 -> {
                int isNative = -1;
                int temp = b0.allocateLocal(TypeKind.REFERENCE);
                b0.aconst_null();
                b0.localVariable(temp, "temp" + slot, CD_MemorySegment, b0.newBoundLabel(), b0.endLabel());
                b0.astore(temp);
                b0.lconst_0();
                int size = b0.allocateLocal(TypeKind.LONG);
                b0.localVariable(size, "size" + slot, CD_long, b0.newBoundLabel(), b0.endLabel());
                b0.lstore(size);
                if (out) {
                    isNative = b0.allocateLocal(TypeKind.BOOLEAN);
                    b0.localVariable(isNative, "isNative" + slot, CD_boolean, b0.newBoundLabel(), b0.endLabel());
                }
                final int isNativeFinal = isNative;
                if (allowNull) {
                    b0.aload(slot);
                    b0.ifThenElse(Opcode.IFNULL, b1 -> {
                        if (out) {
                            b1.iconst_1();
                            b1.istore(isNativeFinal);
                        }
                        b1.getstatic(CD_MemorySegment, "NULL", CD_MemorySegment);
                    }, b1 -> emitNativeOrHeap(b1, temp, size, isNativeFinal));
                } else {
                    emitNativeOrHeap(b0, temp, size, isNativeFinal);
                }
                super.call(b0, steps, index);
                if (out) {
                    b0.iload(isNativeFinal);
                    b0.ifThen(Opcode.IFEQ, b1 -> {
                        // copy the data out of the temporary segment
                        b1.aload(temp);
                        b1.lconst_0();
                        b1.aload(slot);
                        b1.lconst_0();
                        b1.lload(size);
                        b1.invokestatic(CD_MemorySegment, "copy", MethodTypeDesc.of(
                                CD_void,
                                CD_MemorySegment,
                                CD_long,
                                CD_MemorySegment,
                                CD_long,
                                CD_long), true);
                    });
                }
            });
        }
    }

    static final class StringArgumentStep extends Step {

        private final Compilers compilers;
        private final int slot;
        private final String charset;

        StringArgumentStep(final Compilers compilers, final int slot, final String charset) {
            this.compilers = compilers;
            this.slot = slot;
            this.charset = charset;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('*');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            cb.aload(slot);
            cb.ifThenElse(Opcode.IFNONNULL, b1 -> {
                this.compilers.allocatorStep.loadAllocator(b1);
                b1.aload(slot);
                //    default MemorySegment allocateFrom(String str) {
                //    default MemorySegment allocateFrom(String str, Charset charset) {
                if (isUtf8(charset)) {
                    b1.invokeinterface(CD_SegmentAllocator, "allocateFrom", MethodTypeDesc.of(CD_MemorySegment, CD_String));
                } else {
                    b1.loadConstant(
                            DynamicConstantDesc.ofNamed(
                                    CD_Bootstraps_charset,
                                    charset,
                                    CD_Charset));
                    b1.invokeinterface(CD_SegmentAllocator, "allocateFrom",
                            MethodTypeDesc.of(CD_MemorySegment, CD_String, CD_Charset));
                }
            }, b1 -> {
                // a null string is passed as NULL
                b1.getstatic(CD_MemorySegment, "NULL", CD_MemorySegment);
            });
            int strBuf = cb.allocateLocal(TypeKind.REFERENCE);
            cb.astore(strBuf);
            cb.localVariable(strBuf, "strBuf" + slot, CD_MemorySegment, cb.newBoundLabel(), cb.endLabel());
            cb.aload(strBuf);
            super.call(cb, steps, index);
        }
    }

    static class PrimitiveArrayArgumentCopyStep extends Step {
        private final Compilers compilers;
        private final ClassDesc arrayType;
        private final int arraySlot;
        private final boolean in;
        private final boolean out;
        private final boolean zeroed;
        private int segmentSlot;

        private PrimitiveArrayArgumentCopyStep(final Compilers compilers, final ClassDesc arrayType, final int arraySlot,
                final boolean in, final boolean out, final boolean zeroed) {
            this.compilers = compilers;
            this.arrayType = arrayType;
            this.arraySlot = arraySlot;
            this.in = in;
            this.out = out;
            this.zeroed = zeroed;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('*');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            b0.block(b1 -> {
                String layoutName = valueLayoutName(arrayType.componentType());
                ClassDesc layoutType = valueLayoutType(arrayType.componentType());
                b1.aload(arraySlot);
                b1.ifThenElse(Opcode.IFNONNULL, b2 -> {
                    compilers.allocatorStep.loadAllocator(b2);
                    b2.getstatic(CD_ValueLayout, layoutName, layoutType);
                    if (in) {
                        // copy into temp buffer
                        b2.aload(arraySlot);
                        //    default MemorySegment allocateFrom(ValueLayout.Of<Type> elementLayout, <type>... elements) {
                        b2.invokeinterface(CD_SegmentAllocator, "allocateFrom",
                                MethodTypeDesc.of(CD_MemorySegment, layoutType, arrayType));
                    } else {
                        // out-only
                        b2.aload(arraySlot);
                        b2.arraylength();
                        b2.i2l();
                        //    default MemorySegment allocate(MemoryLayout elementLayout, long count) {
                        b2.invokeinterface(CD_SegmentAllocator, "allocate",
                                MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout, CD_long));
                        maybeZeroFill(b2, compilers, zeroed);
                    }
                }, b2 -> {
                    // a null array is passed as NULL, without loading the allocator
                    b2.getstatic(CD_MemorySegment, "NULL", CD_MemorySegment);
                });
                segmentSlot = b1.allocateLocal(TypeKind.REFERENCE);
                b1.localVariable(segmentSlot, "segment" + arraySlot, CD_MemorySegment, b1.newBoundLabel(), b1.endLabel());
                b1.dup();
                b1.astore(segmentSlot);
                // make the call
                super.call(b1, steps, index);
                // copy back to the array if needed
                if (out) {
                    b1.aload(arraySlot);
                    b1.ifThen(Opcode.IFNONNULL, b2 -> {
                        // copy from temp buffer
                        //    static void copy(MemorySegment srcSegment, ValueLayout srcLayout, long srcOffset,
                        //                     Object dstArray, int dstIndex,
                        //                     int elementCount) {
                        b2.aload(segmentSlot); // srcSegment
                        b2.getstatic(CD_ValueLayout, layoutName, layoutType); // srcLayout
                        b2.lconst_0(); // srcOffset
                        b2.aload(arraySlot); // dstArray
                        b2.iconst_0(); // dstIndex
                        b2.aload(arraySlot);
                        b2.arraylength(); // elementCount
                        b2.invokestatic(CD_MemorySegment, "copy",
                                MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_ValueLayout, CD_long, CD_Object, CD_int,
                                        CD_int),
                                true);
                    });
                }
            });
        }
    }

    /**
     * Step that marshals a {@code MemorySegment[]} parameter as a native array of pointers.
     * Allocates a contiguous native segment of {@code ADDRESS}-sized slots and, depending on
     * the {@code @In}/{@code @Out} annotations, copies addresses in before the call
     * and/or reads them back after.
     */
    static class SegmentArrayArgumentCopyStep extends Step {
        private final Compilers compilers;
        private final int arraySlot;
        private final boolean in;
        private final boolean out;
        private final boolean zeroed;
        private final boolean nullElementsAsZero;
        private int segmentSlot;

        private SegmentArrayArgumentCopyStep(final Compilers compilers, final int arraySlot,
                final boolean in, final boolean out, final boolean zeroed, final boolean nullElementsAsZero) {
            this.compilers = compilers;
            this.arraySlot = arraySlot;
            this.in = in;
            this.out = out;
            this.zeroed = zeroed;
            this.nullElementsAsZero = nullElementsAsZero;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('*');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            b0.block(b1 -> {
                b1.aload(arraySlot);
                b1.ifThenElse(Opcode.IFNONNULL, b2 -> {
                    compilers.allocatorStep.loadAllocator(b2);
                    if (in) {
                        // Bootstraps.copySegmentArrayToNative(allocator, array) or copyStructArrayToNative
                        b2.aload(arraySlot);
                        b2.invokestatic(CD_Bootstraps,
                                nullElementsAsZero ? "copyStructArrayToNative" : "copySegmentArrayToNative",
                                MethodTypeDesc.of(CD_MemorySegment, CD_SegmentAllocator, CD_MemorySegmentArray));
                    } else {
                        // out-only: allocator.allocate(ADDRESS, array.length)
                        b2.getstatic(CD_ValueLayout, "ADDRESS", CD_AddressLayout);
                        b2.aload(arraySlot);
                        b2.arraylength();
                        b2.i2l();
                        b2.invokeinterface(CD_SegmentAllocator, "allocate",
                                MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout, CD_long));
                        maybeZeroFill(b2, compilers, zeroed);
                    }
                }, b2 -> {
                    // a null array is passed as NULL, without loading the allocator
                    b2.getstatic(CD_MemorySegment, "NULL", CD_MemorySegment);
                });
                segmentSlot = b1.allocateLocal(TypeKind.REFERENCE);
                b1.localVariable(segmentSlot, "segment" + arraySlot, CD_MemorySegment, b1.newBoundLabel(), b1.endLabel());
                b1.dup();
                b1.astore(segmentSlot);
                // make the call
                super.call(b1, steps, index);
                // copy addresses back if needed
                if (out) {
                    b1.aload(arraySlot);
                    b1.ifThen(Opcode.IFNONNULL, b2 -> {
                        // Bootstraps.copySegmentArrayFromNative(segment, array)
                        b2.aload(segmentSlot);
                        b2.aload(arraySlot);
                        b2.invokestatic(CD_Bootstraps, "copySegmentArrayFromNative",
                                MethodTypeDesc.of(CD_void, CD_MemorySegment, CD_MemorySegmentArray));
                    });
                }
            });
        }
    }

    /**
     * Step that marshals a {@code String[]} parameter as a native array of {@code char *}.
     * As input, each element is copied as a {@code NUL}-terminated string ({@code NULL} for {@code null}),
     * and the array is followed by a {@code NULL} pointer; for {@code @Out} only, the array is zero-filled for the
     * callee to fill in unless {@code zeroed = false} is requested.
     * As output, each element is read back as a string, or {@code null} for a {@code NULL} pointer.
     */
    static class StringArrayArgumentStep extends Step {
        private final Compilers compilers;
        private final int arraySlot;
        private final String charset;
        private final boolean in;
        private final boolean out;
        private final boolean zeroed;

        private StringArrayArgumentStep(final Compilers compilers, final int arraySlot, final String charset,
                final boolean in, final boolean out, final boolean zeroed) {
            this.compilers = compilers;
            this.arraySlot = arraySlot;
            this.charset = charset;
            this.in = in;
            this.out = out;
            this.zeroed = zeroed;
        }

        void addParamDesc(final List<Step> steps, final int index, final StringBuilder sb) {
            sb.append('*');
            super.addParamDesc(steps, index, sb);
        }

        void addDowncallArgsDescs(final List<Step> steps, final int index, final List<ClassDesc> descs) {
            descs.add(CD_MemorySegment);
            super.addDowncallArgsDescs(steps, index, descs);
        }

        private void loadCharset(final CodeBuilder b) {
            if (isUtf8(charset)) {
                b.getstatic(CD_StandardCharsets, "UTF_8", CD_Charset);
            } else {
                b.loadConstant(DynamicConstantDesc.ofNamed(CD_Bootstraps_charset, charset, CD_Charset));
            }
        }

        void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            b0.block(b1 -> {
                b1.aload(arraySlot);
                b1.ifThenElse(Opcode.IFNONNULL, b2 -> {
                    compilers.allocatorStep.loadAllocator(b2);
                    if (in) {
                        // Bootstraps.copyStringArrayToNative(allocator, array, charset)
                        b2.aload(arraySlot);
                        loadCharset(b2);
                        b2.invokestatic(CD_Bootstraps, "copyStringArrayToNative",
                                MethodTypeDesc.of(CD_MemorySegment, CD_SegmentAllocator, CD_String.arrayType(), CD_Charset));
                    } else {
                        // allocator.allocate(ADDRESS, array.length) (zeroed unless @Out(zeroed = false) or arena already zeros)
                        b2.getstatic(CD_ValueLayout, "ADDRESS", CD_AddressLayout);
                        b2.aload(arraySlot);
                        b2.arraylength();
                        b2.i2l();
                        b2.invokeinterface(CD_SegmentAllocator, "allocate",
                                MethodTypeDesc.of(CD_MemorySegment, CD_MemoryLayout, CD_long));
                        maybeZeroFill(b2, compilers, zeroed);
                    }
                }, b2 -> {
                    // a null array is passed as NULL, without loading the allocator
                    b2.getstatic(CD_MemorySegment, "NULL", CD_MemorySegment);
                });
                int segmentSlot = b1.allocateLocal(TypeKind.REFERENCE);
                b1.localVariable(segmentSlot, "segment" + arraySlot, CD_MemorySegment, b1.newBoundLabel(), b1.endLabel());
                b1.dup();
                b1.astore(segmentSlot);
                // make the call
                super.call(b1, steps, index);
                if (out) {
                    b1.aload(arraySlot);
                    b1.ifThen(Opcode.IFNONNULL, b2 -> readBack(b2, segmentSlot));
                }
            });
        }

        /**
         * Emit the loop which reads each element back from the native array.
         * The {@code reinterpret} call is in the generated code, so that it is a restricted call of the caller's module.
         *
         * @param b0 the code builder (must not be {@code null})
         * @param segmentSlot the slot of the native array segment
         */
        private void readBack(final CodeBuilder b0, final int segmentSlot) {
            int idx = b0.allocateLocal(TypeKind.INT);
            b0.iconst_0();
            b0.istore(idx);
            Label loop = b0.newBoundLabel();
            Label done = b0.newLabel();
            b0.iload(idx);
            b0.aload(arraySlot);
            b0.arraylength();
            b0.if_icmpge(done);
            // array[idx] = ptr.address() == 0 ? null : ptr.reinterpret(Long.MAX_VALUE).getString(0, charset)
            b0.aload(arraySlot);
            b0.iload(idx);
            b0.aload(segmentSlot);
            b0.getstatic(CD_ValueLayout, "ADDRESS", CD_AddressLayout);
            b0.iload(idx);
            b0.i2l();
            b0.invokeinterface(CD_MemorySegment, "getAtIndex",
                    MethodTypeDesc.of(CD_MemorySegment, CD_AddressLayout, CD_long));
            b0.dup();
            b0.invokeinterface(CD_MemorySegment, "address", MethodTypeDesc.of(CD_long));
            b0.lconst_0();
            b0.lcmp();
            b0.ifThenElse(Opcode.IFNE, b1 -> {
                b1.loadConstant(Long.MAX_VALUE);
                b1.invokeinterface(CD_MemorySegment, "reinterpret", MethodTypeDesc.of(CD_MemorySegment, CD_long));
                b1.lconst_0();
                if (isUtf8(charset)) {
                    b1.invokeinterface(CD_MemorySegment, "getString", MethodTypeDesc.of(CD_String, CD_long));
                } else {
                    loadCharset(b1);
                    b1.invokeinterface(CD_MemorySegment, "getString", MethodTypeDesc.of(CD_String, CD_long, CD_Charset));
                }
            }, b1 -> {
                b1.pop();
                b1.aconst_null();
            });
            b0.aastore();
            b0.iinc(idx, 1);
            b0.goto_(loop);
            b0.labelBinding(done);
        }
    }

    static class SimpleResultStep extends Step {
        private final ClassDesc returnType;

        SimpleResultStep(final ClassDesc returnType) {
            this.returnType = returnType;
        }

        ClassDesc getReturnType(final List<Step> steps, final int index) {
            return returnType;
        }
    }

    static class StructResultStep extends Step {
        private final DynamicConstantDesc<? extends MemoryLayout> layoutDesc;
        private final String typeName;

        StructResultStep(final DynamicConstantDesc<? extends MemoryLayout> layoutDesc, final String typeName) {
            this.layoutDesc = layoutDesc;
            this.typeName = typeName;
        }

        ClassDesc getReturnType(final List<Step> steps, final int index) {
            return CD_MemorySegment;
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            cb.dup();
            cb.invokeinterface(CD_MemorySegment, "address", MethodTypeDesc.of(CD_long));
            cb.lconst_0();
            cb.lcmp();
            cb.ifThenElse(Opcode.IFNE, b1 -> {
                b1.loadConstant(layoutDesc);
                b1.ldc(typeName);
                b1.invokestatic(CD_Bootstraps, "requireLayout",
                        MethodTypeDesc.of(CD_MemoryLayout, CD_MemoryLayout, CD_String));
                b1.invokeinterface(CD_MemoryLayout, "byteSize", MethodTypeDesc.of(CD_long));
                b1.invokeinterface(CD_MemorySegment, "reinterpret", MethodTypeDesc.of(CD_MemorySegment, CD_long));
            }, b1 -> {
                b1.pop();
                b1.getstatic(CD_MemorySegment, "NULL", CD_MemorySegment);
            });
        }
    }

    static class StringResultStep extends Step {
        private final String charset;

        StringResultStep(final String charset) {
            this.charset = charset;
        }

        ClassDesc getReturnType(final List<Step> steps, final int index) {
            return CD_MemorySegment;
        }

        void call(final CodeBuilder cb, final List<Step> steps, final int index) {
            super.call(cb, steps, index);
            cb.dup();
            cb.invokeinterface(CD_MemorySegment, "address", MethodTypeDesc.of(CD_long));
            cb.lconst_0();
            cb.lcmp();
            cb.ifThenElse(Opcode.IFNE, b1 -> {
                // read up to the terminator, whatever the length
                b1.loadConstant(Long.MAX_VALUE);
                b1.invokeinterface(CD_MemorySegment, "reinterpret", MethodTypeDesc.of(CD_MemorySegment, CD_long));
                b1.lconst_0();
                if (isUtf8(charset)) {
                    b1.invokeinterface(CD_MemorySegment, "getString", MethodTypeDesc.of(CD_String, CD_long));
                } else {
                    b1.loadConstant(
                            DynamicConstantDesc.ofNamed(
                                    CD_Bootstraps_charset,
                                    charset,
                                    CD_Charset));
                    b1.invokeinterface(CD_MemorySegment, "getString", MethodTypeDesc.of(CD_String, CD_long, CD_Charset));
                }
            }, b1 -> {
                // a NULL result is returned as null
                b1.pop();
                b1.aconst_null();
            });
        }
    }

    private static boolean isUtf8(final String charset) {
        return charset == null || charset.equalsIgnoreCase("utf-8") || charset.equalsIgnoreCase("utf_8");
    }
}
