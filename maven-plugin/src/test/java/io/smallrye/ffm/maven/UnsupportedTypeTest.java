package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.MethodParameterInfo;
import java.lang.classfile.attribute.MethodParametersAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleParameterAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The transform goal rejects parameter and return types which it cannot map to a C type.
 */
public final class UnsupportedTypeTest {
    private static final Annotation LINK = Annotation.of(ClassDesc.of("io.smallrye.ffm.Link"));
    private static final Annotation DISPATCH = Annotation.of(ClassDesc.of("io.smallrye.ffm.Dispatch"));
    private static final Annotation IN = Annotation.of(ClassDesc.of("io.smallrye.ffm.In"));
    private static final Annotation OUT = Annotation.of(ClassDesc.of("io.smallrye.ffm.Out"));
    private static final Annotation VARIADIC = Annotation.of(ClassDesc.of("io.smallrye.ffm.Variadic"));
    private static final Annotation CAPTURE = Annotation.of(ClassDesc.of("io.smallrye.ffm.Capture"));
    private static final Annotation RETURN = Annotation.of(ClassDesc.of("io.smallrye.ffm.Return"));
    private static final Annotation STRUCT = Annotation.of(ClassDesc.of("io.smallrye.ffm.Struct"));
    private static final Annotation BY_VALUE = Annotation.of(ClassDesc.of("io.smallrye.ffm.ByValue"));
    private static final ClassDesc CD_ARENA = ClassDesc.of("java.lang.foreign.Arena");
    private static final ClassDesc CD_SEGMENT_ALLOCATOR = ClassDesc.of("java.lang.foreign.SegmentAllocator");
    private static final ClassDesc CD_MEMORY_SEGMENT = ClassDesc.of("java.lang.foreign.MemorySegment");
    private static final ClassDesc CD_ERRNO_CONSUMER = ClassDesc.of("io.smallrye.ffm.ErrnoConsumer");
    private static final ClassDesc CD_AS = ClassDesc.of("io.smallrye.ffm.As");
    private static final ClassDesc CD_AS_TYPE = ClassDesc.of("io.smallrye.ffm.AsType");

    private static Annotation as(String enumName) {
        return Annotation.of(CD_AS, AnnotationElement.of("value", AnnotationValue.ofEnum(CD_AS_TYPE, enumName)));
    }

    @TempDir
    Path dir;

    public UnsupportedTypeTest() {
    }

    @Test
    public void testStringArrayInputIsAccepted() throws Exception {
        writeNative("strlenArray", MethodTypeDesc.of(CD_long, CD_String.arrayType()), List.of());
        transform();
    }

    @Test
    public void testStringArrayInOnlyIsAccepted() throws Exception {
        writeNative("strlenArray", MethodTypeDesc.of(CD_long, CD_String.arrayType()), List.of(List.of(IN)));
        assertEquals(List.of(), transform());
    }

    @Test
    public void testStringArrayWithoutInOrOutWarns() throws Exception {
        writeNative("strlenArray", MethodTypeDesc.of(CD_long, CD_String.arrayType()), List.of());
        List<String> warnings = transform();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("Native method org.example.Natives.strlenArray: parameter 0 (p0) has neither"),
                warnings.get(0));
    }

    @Test
    public void testStringArrayInOutDoesNotWarn() throws Exception {
        writeNative("strlenArray", MethodTypeDesc.of(CD_long, CD_String.arrayType()), List.of(List.of(IN, OUT)));
        assertEquals(List.of(), transform());
    }

    @Test
    public void testNestedStringArrayIsRejected() throws Exception {
        writeNative("takesStrings", MethodTypeDesc.of(CD_void, CD_String.arrayType(2)), List.of());
        MojoFailureException e = assertThrows(MojoFailureException.class, this::transform);
        assertTrue(e.getMessage().contains("org.example.Natives.takesStrings"), e.getMessage());
        assertTrue(e.getMessage().contains("parameter 0 (p0)"), e.getMessage());
        assertTrue(e.getMessage().contains("java.lang.String[][]"), e.getMessage());
    }

    @Test
    public void testObjectParameterIsRejected() throws Exception {
        writeNative("takesObject", MethodTypeDesc.of(CD_int, CD_int, CD_Object), List.of());
        MojoFailureException e = assertThrows(MojoFailureException.class, this::transform);
        assertTrue(e.getMessage().contains("org.example.Natives.takesObject"), e.getMessage());
        assertTrue(e.getMessage().contains("parameter 1 (p1)"), e.getMessage());
        assertTrue(e.getMessage().contains("java.lang.Object"), e.getMessage());
    }

    @Test
    public void testNestedArrayParameterIsRejected() throws Exception {
        writeNative("takesMatrix", MethodTypeDesc.of(CD_void, CD_int.arrayType(2)), List.of());
        MojoFailureException e = assertThrows(MojoFailureException.class, this::transform);
        assertTrue(e.getMessage().contains("int[][]"), e.getMessage());
    }

    @Test
    public void testListReturnIsRejected() throws Exception {
        writeNative("returnsList", MethodTypeDesc.of(CD_List), List.of());
        MojoFailureException e = assertThrows(MojoFailureException.class, this::transform);
        assertTrue(e.getMessage().contains("org.example.Natives.returnsList"), e.getMessage());
        assertTrue(e.getMessage().contains("return type java.util.List"), e.getMessage());
    }

    @Test
    public void testArrayReturnIsRejected() throws Exception {
        writeNative("returnsBytes", MethodTypeDesc.of(CD_byte.arrayType()), List.of());
        MojoFailureException e = assertThrows(MojoFailureException.class, this::transform);
        assertTrue(e.getMessage().contains("return type byte[]"), e.getMessage());
    }

    @Test
    public void testStringArrayOutIsAccepted() throws Exception {
        writeNative("getString", MethodTypeDesc.of(CD_int, CD_String, CD_String.arrayType()),
                List.of(List.of(), List.of(OUT)));
        transform();
    }

    @Test
    public void testZeroArgDispatchIsRejected() throws Exception {
        writeNative(DISPATCH, "badDispatch", MethodTypeDesc.of(CD_void), List.of());
        assertThrows(MojoFailureException.class, this::transform);
    }

    @Test
    public void testVoidAsTypeOnParameterIsRejected() throws Exception {
        writeNative(LINK, "badParamAs", MethodTypeDesc.of(CD_void, CD_int), List.of(List.of(as("void_"))));
        assertThrows(MojoFailureException.class, this::transform);
    }

    @Test
    public void testVoidAsTypeOnNonVoidReturnIsRejected() throws Exception {
        writeNative(List.of(LINK, as("void_")), "badReturnAs", MethodTypeDesc.of(CD_int), List.of());
        assertThrows(MojoFailureException.class, this::transform);
    }

    @Test
    public void testNonVoidAsTypeOnVoidReturnIsAccepted() throws Exception {
        writeNative(List.of(LINK, as("s32")), "discardReturnAs", MethodTypeDesc.of(CD_void), List.of());
        transform();
    }

    @Test
    public void testVoidAsTypeOnVoidReturnIsAccepted() throws Exception {
        writeNative(List.of(LINK, as("void_")), "goodVoidReturnAs", MethodTypeDesc.of(CD_void), List.of());
        transform();
    }

    @Test
    public void testMultipleArenaParametersAreRejected() throws Exception {
        writeNative("dupArena", MethodTypeDesc.of(CD_void, CD_ARENA, CD_SEGMENT_ALLOCATOR), List.of());
        assertThrows(MojoFailureException.class, this::transform);
    }

    @Test
    public void testVariadicOnNonNativeParameterIsRejected() throws Exception {
        writeNative("varArena", MethodTypeDesc.of(CD_void, CD_ARENA), List.of(List.of(VARIADIC)));
        assertThrows(MojoFailureException.class, this::transform);

        writeNative("varErrno", MethodTypeDesc.of(CD_void, CD_ERRNO_CONSUMER), List.of(List.of(VARIADIC)));
        assertThrows(MojoFailureException.class, this::transform);

        writeNative("varCapture", MethodTypeDesc.of(CD_void, CD_MEMORY_SEGMENT, CD_ERRNO_CONSUMER),
                List.of(List.of(CAPTURE, VARIADIC), List.of()));
        assertThrows(MojoFailureException.class, this::transform);
    }

    @Test
    public void testCaptureWithNoFlagsOrConsumersIsRejected() throws Exception {
        writeNative("emptyCapture", MethodTypeDesc.of(CD_void, CD_MEMORY_SEGMENT), List.of(List.of(CAPTURE)));
        assertThrows(MojoFailureException.class, this::transform);
    }

    @Test
    public void testCaptureWithConsumerAndNoFlagsIsAccepted() throws Exception {
        writeNative("captureWithConsumer", MethodTypeDesc.of(CD_void, CD_MEMORY_SEGMENT, CD_ERRNO_CONSUMER),
                List.of(List.of(CAPTURE), List.of()));
        transform();
    }

    @Test
    public void testReturnAnnotationValidation() throws Exception {
        // @Return on plain MemorySegment (non-@Struct/@Union) is rejected
        writeNative("withReturn", MethodTypeDesc.of(CD_void, CD_MEMORY_SEGMENT), List.of(List.of(RETURN)));
        assertThrows(MojoFailureException.class, this::transform);

        // @Return on @Struct with non-void return type is rejected
        ClassDesc pt = writeStruct("Pt");
        writeNative("withReturnNonVoid", MethodTypeDesc.of(CD_int, pt), List.of(List.of(RETURN)));
        assertThrows(MojoFailureException.class, this::transform);

        // Multiple @Return parameters are rejected
        writeNative("withMultipleReturns", MethodTypeDesc.of(CD_void, pt, pt),
                List.of(List.of(RETURN), List.of(RETURN)));
        assertThrows(MojoFailureException.class, this::transform);

        // @Return combined with @Out is rejected
        writeNative("withReturnAndOut", MethodTypeDesc.of(CD_void, pt), List.of(List.of(RETURN, OUT)));
        assertThrows(MojoFailureException.class, this::transform);

        // Valid @Return on @Struct with void return is accepted
        writeNative("withValidReturn", MethodTypeDesc.of(CD_void, pt), List.of(List.of(RETURN)));
        transform();
    }

    @Test
    public void testByValueAndStructValidation() throws Exception {
        ClassDesc pt = writeStruct("Pt");
        // @ByValue return without Arena/SegmentAllocator is rejected
        writeTypeUseReturnNative("byValNoAlloc", MethodTypeDesc.of(pt), List.of(BY_VALUE));
        MojoFailureException e1 = assertThrows(MojoFailureException.class, this::transform);
        assertTrue(e1.getMessage().contains("requires an Arena or SegmentAllocator"), e1.getMessage());

        // @ByValue return WITH Arena is accepted
        writeTypeUseReturnNative("byValWithAlloc", MethodTypeDesc.of(pt, CD_ARENA), List.of(BY_VALUE));
        transform();

        // Multi-dimensional struct array parameter is rejected
        writeNative("multiDimStruct", MethodTypeDesc.of(CD_void, pt.arrayType(2)), List.of());
        assertThrows(MojoFailureException.class, this::transform);
    }

    private ClassDesc writeStruct(String simpleName) throws Exception {
        Path pkg = Files.createDirectories(dir.resolve("org/example"));
        ClassDesc desc = ClassDesc.of("org.example." + simpleName);
        byte[] bytes = ClassFile.of().build(desc, zb -> {
            zb.with(RuntimeInvisibleAnnotationsAttribute.of(List.of(STRUCT)));
            zb.withField("x", CD_int, ClassFile.ACC_PUBLIC);
        });
        Files.write(pkg.resolve(simpleName + ".class"), bytes);
        return desc;
    }

    private void writeTypeUseReturnNative(String name, MethodTypeDesc type, List<Annotation> retTypeAnns)
            throws Exception {
        Path pkg = Files.createDirectories(dir.resolve("org/example"));
        List<java.lang.classfile.TypeAnnotation> tas = retTypeAnns.stream()
                .map(ann -> java.lang.classfile.TypeAnnotation.of(
                        java.lang.classfile.TypeAnnotation.TargetInfo.ofMethodReturn(),
                        List.of(),
                        ann))
                .toList();
        byte[] bytes = ClassFile.of().build(ClassDesc.of("org.example.Natives"), zb -> {
            zb.withMethod(name, type, ClassFile.ACC_STATIC | ClassFile.ACC_NATIVE, mb -> {
                mb.with(RuntimeInvisibleAnnotationsAttribute.of(List.of(LINK)));
                mb.with(java.lang.classfile.attribute.RuntimeInvisibleTypeAnnotationsAttribute.of(tas));
            });
        });
        Files.write(pkg.resolve("Natives.class"), bytes);
    }

    private List<String> transform() throws Exception {
        List<String> warnings = new ArrayList<>();
        TransformMojo mojo = new TransformMojo();
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void warn(CharSequence content) {
                warnings.add(content.toString());
            }
        });
        Field field = TransformMojo.class.getDeclaredField("classesDirectory");
        field.setAccessible(true);
        field.set(mojo, dir.toFile());
        mojo.execute();
        return warnings;
    }

    /**
     * Write a class with one {@code @Link} method, as {@code javac -parameters} would compile it.
     */
    private void writeNative(String name, MethodTypeDesc type, List<List<Annotation>> paramAnnotations) throws Exception {
        writeNative(LINK, name, type, paramAnnotations);
    }

    private void writeNative(Annotation methodAnn, String name, MethodTypeDesc type, List<List<Annotation>> paramAnnotations)
            throws Exception {
        writeNative(List.of(methodAnn), name, type, paramAnnotations);
    }

    private void writeNative(List<Annotation> methodAnns, String name, MethodTypeDesc type,
            List<List<Annotation>> paramAnnotations) throws Exception {
        Path pkg = Files.createDirectories(dir.resolve("org/example"));
        byte[] bytes = ClassFile.of().build(ClassDesc.of("org.example.Natives"), zb -> {
            zb.withMethod(name, type, ClassFile.ACC_STATIC | ClassFile.ACC_NATIVE, mb -> {
                mb.with(RuntimeInvisibleAnnotationsAttribute.of(methodAnns));
                if (!paramAnnotations.isEmpty()) {
                    mb.with(RuntimeInvisibleParameterAnnotationsAttribute.of(paramAnnotations));
                }
                mb.with(MethodParametersAttribute.of(IntStream.range(0, type.parameterCount())
                        .mapToObj(i -> MethodParameterInfo.ofParameter(Optional.of("p" + i), 0))
                        .toList()));
            });
        });
        Files.write(pkg.resolve("Natives.class"), bytes);
        assertTrue(Files.exists(pkg.resolve("Natives.class")));
    }
}
