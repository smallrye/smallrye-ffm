package io.smallrye.ffm.maven;

import static io.smallrye.classfile.ClassFile.*;
import static java.lang.constant.ConstantDescs.*;

import java.lang.constant.ClassDesc;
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
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import io.smallrye.classfile.AccessFlags;
import io.smallrye.classfile.Annotation;
import io.smallrye.classfile.AnnotationElement;
import io.smallrye.classfile.AnnotationValue;
import io.smallrye.classfile.Attributes;
import io.smallrye.classfile.ClassBuilder;
import io.smallrye.classfile.ClassElement;
import io.smallrye.classfile.ClassModel;
import io.smallrye.classfile.CodeBuilder;
import io.smallrye.classfile.CodeElement;
import io.smallrye.classfile.CodeModel;
import io.smallrye.classfile.Label;
import io.smallrye.classfile.MethodElement;
import io.smallrye.classfile.MethodModel;
import io.smallrye.classfile.Opcode;
import io.smallrye.classfile.PseudoInstruction;
import io.smallrye.classfile.TypeKind;
import io.smallrye.classfile.attribute.CodeAttribute;
import io.smallrye.classfile.attribute.MethodParameterInfo;
import io.smallrye.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import io.smallrye.classfile.attribute.RuntimeInvisibleParameterAnnotationsAttribute;
import io.smallrye.classfile.constantpool.LoadableConstantEntry;
import io.smallrye.classfile.extras.reflect.AccessFlag;
import io.smallrye.classfile.instruction.ConstantInstruction;
import io.smallrye.classfile.instruction.InvokeInstruction;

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
                && (processMethodForConstants(mm, zb) || processNativeMethod(mm, cm, zb, warnings))) {
            return true;
        } else {
            zb.with(ce);
            return false;
        }
    }

    private static boolean processMethodForConstants(MethodModel mm, ClassBuilder zb) {
        if (mm.code().isEmpty()) {
            return false;
        }
        CodeModel cm = mm.code().get();
        List<CodeElement> elementList = cm.elementList();
        ArrayList<CodeElement> newElements = new ArrayList<>(elementList.size());
        boolean found = false;
        for (CodeElement ce : elementList) {
            newElements.add(ce);
            int size = newElements.size();
            int seek = size - 1;
            if (newElements.get(seek) instanceof InvokeInstruction ii
                    && ii.opcode() == Opcode.INVOKESTATIC
                    && ii.owner().asInternalName().equals("io/smallrye/ffm/Bootstraps")
                    && ii.method().name().equalsString("staticMethod")) {
                int s3 = prevInstruction(newElements, seek);
                int s2 = prevInstruction(newElements, s3);
                int s1 = prevInstruction(newElements, s2);
                int s0 = prevInstruction(newElements, s1);
                if (s0 >= 0
                        && newElements.get(s3) instanceof ConstantInstruction.IntrinsicConstantInstruction ic3
                        && ic3.constantValue() instanceof Integer isInterface
                        && newElements.get(s2) instanceof ConstantInstruction.LoadConstantInstruction ldc2
                        && ldc2.constantValue() instanceof String methodTypeStr
                        && newElements.get(s1) instanceof ConstantInstruction.LoadConstantInstruction ldc1
                        && ldc1.constantValue() instanceof String methodName
                        && newElements.get(s0) instanceof ConstantInstruction.LoadConstantInstruction ldc0
                        && ldc0.constantValue() instanceof ClassDesc owner) {
                    found = true;
                    newElements.subList(s0, size).clear();
                    LoadableConstantEntry lce = zb.constantPool().methodHandleEntry(
                            MethodHandleDesc.ofMethod(
                                    isInterface.intValue() == 0 ? DirectMethodHandleDesc.Kind.STATIC
                                            : DirectMethodHandleDesc.Kind.INTERFACE_STATIC,
                                    owner,
                                    methodName,
                                    MethodTypeDesc.ofDescriptor(methodTypeStr)));
                    newElements.add(ConstantInstruction.ofLoad(Opcode.LDC_W, lce));
                }
            }
        }
        if (found) {
            zb.withMethod(mm.methodName(), mm.methodType(), mm.flags().flagsMask(), mb -> {
                for (MethodElement me : mm.elementList()) {
                    if (me instanceof CodeAttribute) {
                        mb.withCode(cb -> newElements.forEach(cb::with));
                    } else {
                        mb.with(me);
                    }
                }
            });
        }
        return found;
    }

    private static int prevInstruction(List<CodeElement> elements, int seek) {
        while (seek > 0) {
            if (!(elements.get(--seek) instanceof PseudoInstruction)) {
                return seek;
            }
        }
        return -1;
    }

    private static final List<String> defaultLibs = List.of("<<LOADER>>", "<<SYSTEM>>");

    private static boolean processNativeMethod(MethodModel mm, final ClassModel cm, ClassBuilder zb,
            final Consumer<String> warnings) {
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
        String upcallTarget = null;
        String outputCharset = null;
        String name = mm.methodName().stringValue();
        ClassDesc returnType = mm.methodTypeSymbol().returnType();
        String retAsType = returnType.descriptorString().equals("V") ? "void_" : defaultAsType(returnType);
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
                    case "Lio/smallrye/ffm/Upcall;" -> {
                        for (AnnotationElement element : annotation.elements()) {
                            if (element.name().equalsString("value")
                                    && element.value() instanceof AnnotationValue.OfString os) {
                                upcallTarget = os.stringValue();
                            }
                        }
                    }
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
                        for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "value" -> {
                                    if (value instanceof AnnotationValue.OfEnum oe) {
                                        retAsType = oe.constantName().stringValue();
                                    }
                                }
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
        if (upcallTarget != null) {
            if (link || dispatch) {
                throw new IllegalArgumentException("Cannot combine @Upcall with @Link or @Dispatch on the same member");
            }
            processUpcallMethod(mm, cm, zb, upcallTarget);
            return true;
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

        List<List<Annotation>> paListList = mm
                .findAttribute(Attributes.runtimeInvisibleParameterAnnotations())
                .map(RuntimeInvisibleParameterAnnotationsAttribute::parameterAnnotations)
                .orElse(Collections.nCopies(paramCnt, List.of()));

        int annOffs = Math.max(0, paramCnt - paListList.size());

        Compilers compilers = new Compilers();
        List<Step> steps = new ArrayList<>(paramCnt * 2);
        int varOffs = mm.flags().has(AccessFlag.STATIC) ? 0 : 1;

        // LV indexes
        int capture = -1;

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
            boolean in = false, out = false, zeroed = true;
            String charset = null;
            String asType = defaultAsType(mtd.parameterType(i));
            // first check annotations
            for (Annotation annotation : annotations) {
                switch (annotation.className().stringValue()) {
                    case "Lio/smallrye/ffm/As;" -> {
                        if (dispatch && i == 0) {
                            throw firstDispatchArgViolation();
                        }
                        // explicit type
                        loop: for (AnnotationElement element : annotation.elements()) {
                            AnnotationValue value = element.value();
                            switch (element.name().stringValue()) {
                                case "value" -> {
                                    if (value instanceof AnnotationValue.OfEnum oe) {
                                        asType = oe.constantName().stringValue();
                                        if (asType.equals("void_")) {
                                            throw new IllegalArgumentException(
                                                    parameterName(cm, mm, i) + " cannot be annotated with @As(void_)");
                                        }
                                    }
                                    break loop;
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
                    case "Lio/smallrye/ffm/Return;" ->
                        throw new IllegalArgumentException(parameterName(cm, mm, i) + ": @Return is not yet supported");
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
            String paramDesc = mtd.parameterType(i).descriptorString();
            if (dispatch && i == 0) {
                if (paramDesc.equals("Ljava/lang/foreign/MemorySegment;")) {
                    steps.add(new UserSymbolStep(i));
                    slot++;
                    continue;
                } else {
                    throw firstDispatchArgViolation();
                }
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
                        steps.add(new SimpleArgumentStep(mtd.parameterType(i), asType, slot));
                    } else {
                        if (compilers.allocatorStep == null) {
                            compilers.allocatorStep = new OnDemandArenaStep();
                        }
                        steps.add(new PrimitiveArrayArgumentCopyStep(compilers, mtd.parameterType(i), slot, in, out,
                                zeroed));
                    }
                }
                case "Ljava/lang/foreign/MemorySegment;" -> {
                    if (heap) {
                        steps.add(new SimpleArgumentStep(mtd.parameterType(i), asType, slot));
                    } else {
                        if (compilers.allocatorStep == null) {
                            compilers.allocatorStep = new OnDemandArenaStep();
                        }
                        steps.add(new SegmentArgumentStep(compilers, slot, in, out, zeroed));
                    }
                }
                case "[Ljava/lang/foreign/MemorySegment;" -> {
                    if (compilers.allocatorStep == null) {
                        compilers.allocatorStep = new OnDemandArenaStep();
                    }
                    steps.add(new SegmentArrayArgumentCopyStep(compilers, slot, in, out, zeroed));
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
                    if (!isSupportedSimpleType(mtd.parameterType(i))) {
                        throw unsupportedParameter(cm, mm, i, "it cannot be mapped to a C type");
                    }
                    steps.add(new SimpleArgumentStep(mtd.parameterType(i), asType, slot));
                }
            }
            slot += TypeKind.from(mtd.parameterType(i)).slotSize();
        }
        if (variadic == -2) {
            steps.add(new VariadicMarkerStep());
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
            steps.add(insertionPoint, compilers.captureStep);
        }
        if (compilers.allocatorStep != null) {
            steps.add(insertionPoint, compilers.allocatorStep);
        }

        switch (mtd.returnType().descriptorString()) {
            case "Ljava/lang/String;" -> steps.add(new StringResultStep(outputCharset));
            default -> steps.add(new SimpleResultStep(mtd.returnType()));
        }

        steps.addLast(new InvokeStep());

        zb.withMethod(mm.methodName().stringValue(), mm.methodTypeSymbol(), mm.flags().flagsMask() & ~ACC_NATIVE, mb -> {
            for (MethodElement me : mm.elementList()) {
                if (me instanceof AccessFlags || me instanceof CodeElement) {
                    // skip it
                } else {
                    mb.with(me);
                }
            }
            mb.withCode(cb -> {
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
                        ClassDesc paramType = mtd.parameterType(i);
                        final MethodParameterInfo param = parameters.get(i);
                        if (param.name().isPresent()) {
                            cb.localVariable(paramSlot, param.name().get().stringValue(), paramType, cb.startLabel(),
                                    cb.endLabel());
                        }
                        paramSlot += TypeKind.from(paramType).slotSize();
                    }
                });
                steps.getFirst().call(cb, steps, 0);
            });
        });
        return true;
    }

    /**
     * Replace the body of an {@link io.smallrye.ffm.Upcall @Upcall} method with a call site which creates the stub.
     */
    private static void processUpcallMethod(MethodModel mm, ClassModel cm, ClassBuilder zb, String targetName) {
        String memberName = mm.methodName().stringValue();
        if (!mm.flags().has(AccessFlag.STATIC)) {
            throw new IllegalArgumentException("@Upcall method " + memberName + " must be static");
        }
        if (!mm.methodTypeSymbol().equals(MethodTypeDesc.of(CD_MemorySegment, CD_Arena))) {
            throw new IllegalArgumentException("@Upcall method " + memberName
                    + " must take a single Arena and return MemorySegment");
        }
        List<MethodModel> targets = cm.methods().stream()
                .filter(m -> m.methodName().equalsString(targetName))
                .toList();
        if (targets.size() != 1) {
            throw new IllegalArgumentException("@Upcall method " + memberName + " needs exactly one method named "
                    + targetName + " in the same class, found " + targets.size());
        }
        MethodModel target = targets.getFirst();
        if (!target.flags().has(AccessFlag.STATIC) || target.flags().has(AccessFlag.NATIVE)) {
            throw new IllegalArgumentException("The @Upcall target " + targetName + " must be a static Java method");
        }
        MethodTypeDesc ttd = target.methodTypeSymbol();
        int paramCnt = ttd.parameterCount();
        List<List<Annotation>> paListList = target
                .findAttribute(Attributes.runtimeInvisibleParameterAnnotations())
                .map(RuntimeInvisibleParameterAnnotationsAttribute::parameterAnnotations)
                .orElse(Collections.nCopies(paramCnt, List.of()));
        int annOffs = paramCnt - paListList.size();
        StringBuilder desc = new StringBuilder("(");
        for (int i = 0; i < paramCnt; i++) {
            ClassDesc paramType = ttd.parameterType(i);
            checkUpcallType(paramType, targetName);
            String asType = defaultAsType(paramType);
            for (Annotation annotation : i < annOffs ? List.<Annotation> of() : paListList.get(i)) {
                if (annotation.className().equalsString("Lio/smallrye/ffm/As;")) {
                    asType = readAsAnnotation(annotation, asType);
                }
            }
            desc.append(asTypeToDesc(asType));
        }
        desc.append(')');
        ClassDesc returnType = ttd.returnType();
        if (returnType.descriptorString().equals("V")) {
            desc.append('V');
        } else {
            if (returnType.descriptorString().equals("Ljava/lang/String;")) {
                throw new IllegalArgumentException("The @Upcall target " + targetName + " cannot return String");
            }
            checkUpcallType(returnType, targetName);
            String asType = defaultAsType(returnType);
            Optional<RuntimeInvisibleAnnotationsAttribute> tria = target
                    .findAttribute(Attributes.runtimeInvisibleAnnotations());
            if (tria.isPresent()) {
                for (Annotation annotation : tria.get().annotations()) {
                    if (annotation.className().equalsString("Lio/smallrye/ffm/As;")) {
                        asType = readAsAnnotation(annotation, asType);
                    }
                }
            }
            desc.append(asTypeToDesc(asType));
        }
        ClassDesc owner = cm.thisClass().asSymbol();
        DirectMethodHandleDesc targetHandle = MethodHandleDesc.ofMethod(
                cm.flags().has(AccessFlag.INTERFACE) ? DirectMethodHandleDesc.Kind.INTERFACE_STATIC
                        : DirectMethodHandleDesc.Kind.STATIC,
                owner, targetName, ttd);
        zb.withMethod(mm.methodName().stringValue(), mm.methodTypeSymbol(), mm.flags().flagsMask() & ~ACC_NATIVE, mb -> {
            for (MethodElement me : mm.elementList()) {
                if (!(me instanceof AccessFlags || me instanceof CodeElement)) {
                    mb.with(me);
                }
            }
            mb.withCode(cb -> {
                cb.aload(0);
                cb.invokedynamic(DynamicCallSiteDesc.of(CD_Bootstraps_upcall, desc.toString(),
                        MethodTypeDesc.of(CD_MemorySegment, CD_Arena), targetHandle));
                cb.areturn();
            });
        });
    }

    private static void checkUpcallType(ClassDesc type, String targetName) {
        switch (type.descriptorString()) {
            case "Z", "B", "C", "S", "I", "J", "F", "D", "Ljava/lang/foreign/MemorySegment;", "Ljava/lang/String;" -> {
            }
            default -> throw new IllegalArgumentException("The @Upcall target " + targetName
                    + " uses " + type.displayName() + ", but only primitive types, MemorySegment and String are supported");
        }
    }

    private static String readAsAnnotation(Annotation annotation, String defaultValue) {
        for (AnnotationElement element : annotation.elements()) {
            if (element.name().equalsString("value") && element.value() instanceof AnnotationValue.OfEnum oe) {
                return oe.constantName().stringValue();
            }
        }
        return defaultValue;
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

    private static final DirectMethodHandleDesc CD_Bootstraps_autoArena = ofConstantBootstrap(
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
    private static final DirectMethodHandleDesc CD_Bootstraps_upcall = ofCallsiteBootstrap(
            CD_Bootstraps,
            "upcall",
            CD_CallSite,
            CD_MethodHandle);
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

        public void call(final CodeBuilder b0, final List<Step> steps, final int index) {
            // get the downcall descriptor
            List<ClassDesc> downcallDescs = new ArrayList<>(steps.size());
            steps.getFirst().addDowncallArgsDescs(steps, 0, downcallDescs);
            StringBuilder descBuilder = new StringBuilder(64);
            steps.getFirst().setUpDesc(steps, 0, descBuilder);
            ClassDesc returnType = steps.getFirst().getReturnType(steps, 0);
            MethodTypeDesc downcallDesc = MethodTypeDesc.of(returnType, downcallDescs);
            // do not call super (we are the end)
            // write the actual call
            b0.invokedynamic(DynamicCallSiteDesc.of(
                    CD_Bootstraps_downcall,
                    descBuilder.toString(),
                    downcallDesc));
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
        private final boolean in, out, zeroed;

        SegmentArgumentStep(final Compilers compilers, final int slot, final boolean in, final boolean out,
                final boolean zeroed) {
            this.compilers = compilers;
            this.slot = slot;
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
                b0.aload(slot);
                b0.invokeinterface(CD_MemorySegment, "isNative", MethodTypeDesc.of(CD_boolean));
                if (out) {
                    // save for later
                    isNative = b0.allocateLocal(TypeKind.BOOLEAN);
                    b0.dup();
                    b0.localVariable(isNative, "isNative" + slot, CD_boolean, b0.newBoundLabel(), b0.endLabel());
                    b0.istore(isNative);
                }
                b0.ifThenElse(b1 -> {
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
                super.call(b0, steps, index);
                if (out) {
                    b0.iload(isNative);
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
        private int segmentSlot;

        private SegmentArrayArgumentCopyStep(final Compilers compilers, final int arraySlot,
                final boolean in, final boolean out, final boolean zeroed) {
            this.compilers = compilers;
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
                b1.aload(arraySlot);
                b1.ifThenElse(Opcode.IFNONNULL, b2 -> {
                    compilers.allocatorStep.loadAllocator(b2);
                    if (in) {
                        // Bootstraps.copySegmentArrayToNative(allocator, array)
                        b2.aload(arraySlot);
                        b2.invokestatic(CD_Bootstraps, "copySegmentArrayToNative",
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
