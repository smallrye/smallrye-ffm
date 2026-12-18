package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.CD_void;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.MethodParameterInfo;
import java.lang.classfile.attribute.MethodParametersAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the {@code Bootstraps.callStateHandle} constant names emitted for call-state consumers.
 */
public final class CaptureStateHandleTest {
    private static final Annotation LINK = Annotation.of(ClassDesc.of("io.smallrye.ffm.Link"));
    private static final ClassDesc CD_LAST_ERROR_CONSUMER = ClassDesc.of("io.smallrye.ffm.LastErrorConsumer");
    private static final ClassDesc CD_WSA_LAST_ERROR_CONSUMER = ClassDesc.of("io.smallrye.ffm.WSALastErrorConsumer");

    @TempDir
    Path dir;

    /**
     * Construct a new instance.
     */
    public CaptureStateHandleTest() {
    }

    /**
     * Verify that {@code LastErrorConsumer} and {@code WSALastErrorConsumer} resolve
     * {@code "GetLastError"} and {@code "WSAGetLastError"} in {@code Linker.Option.captureStateLayout()}.
     */
    @Test
    public void testLastErrorCallStateNames() throws Exception {
        Path pkg = Files.createDirectories(dir.resolve("org/example"));
        Path classFile = pkg.resolve("WinErrors.class");
        MethodTypeDesc type = MethodTypeDesc.of(CD_void, CD_LAST_ERROR_CONSUMER, CD_WSA_LAST_ERROR_CONSUMER);
        byte[] bytes = ClassFile.of().build(ClassDesc.of("org.example.WinErrors"), zb -> zb.withMethod(
                "check", type, ClassFile.ACC_STATIC | ClassFile.ACC_NATIVE, mb -> {
                    mb.with(RuntimeInvisibleAnnotationsAttribute.of(LINK));
                    mb.with(MethodParametersAttribute.of(IntStream.range(0, type.parameterCount())
                            .mapToObj(i -> MethodParameterInfo.ofParameter(Optional.of("p" + i), 0))
                            .toList()));
                }));
        Files.write(classFile, bytes);

        TransformMojo mojo = new TransformMojo();
        mojo.setLog(new SystemStreamLog());
        Field field = TransformMojo.class.getDeclaredField("classesDirectory");
        field.setAccessible(true);
        field.set(mojo, dir.toFile());
        mojo.execute();

        ClassModel transformed = ClassFile.of().parse(Files.readAllBytes(classFile));
        Set<String> callStateNames = new HashSet<>();
        for (MethodModel mm : transformed.methods()) {
            if (mm.methodName().stringValue().equals("check")) {
                Optional<CodeModel> code = mm.code();
                assertTrue(code.isPresent());
                code.get().forEach(element -> {
                    if (element instanceof ConstantInstruction.LoadConstantInstruction ldc
                            && ldc.constantValue() instanceof DynamicConstantDesc<?> dcd
                            && dcd.bootstrapMethod().methodName().equals("callStateHandle")) {
                        callStateNames.add(dcd.constantName());
                    }
                });
            }
        }
        assertEquals(Set.of("GetLastError", "WSAGetLastError"), callStateNames);
    }
}
