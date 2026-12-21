package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.CD_void;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleTypeAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for Phase 3 struct/union discovery, cycle detection, YAML external layout validation,
 * and constructor poisoning in {@code smallrye-ffm-maven-plugin}.
 */
public final class StructDiscoveryAndLayoutTest {
    private static final ClassDesc CD_STRUCT = ClassDesc.of("io.smallrye.ffm.Struct");
    private static final ClassDesc CD_UNION = ClassDesc.of("io.smallrye.ffm.Union");
    private static final ClassDesc CD_LAYOUT_STRATEGY = ClassDesc.of("io.smallrye.ffm.LayoutStrategy");
    private static final ClassDesc CD_AS = ClassDesc.of("io.smallrye.ffm.As");
    private static final ClassDesc CD_AS_TYPE = ClassDesc.of("io.smallrye.ffm.AsType");
    private static final ClassDesc CD_BY_VALUE = ClassDesc.of("io.smallrye.ffm.ByValue");
    private static final ClassDesc CD_LENGTH = ClassDesc.of("io.smallrye.ffm.Length");
    private static final ClassDesc CD_NATIVE_INT_VALUED = ClassDesc.of("io.smallrye.ffm.NativeIntValued");

    @TempDir
    Path tempDir;

    /**
     * Construct a new instance.
     */
    public StructDiscoveryAndLayoutTest() {
    }

    /**
     * Verify cross-classpath struct & {@code NativeIntValued} enum discovery, multi-dimensional
     * {@code @Length}/{@code @ByValue} parsing, and constructor poisoning while preserving fields and annotations.
     */
    @Test
    public void testCrossClasspathStructAndPoisonedConstructor() throws Exception {
        Path depJar = tempDir.resolve("dep.jar");
        byte[] depEnumBytes = buildNativeIntEnum("org.dep.MyFlags");
        byte[] depPointBytes = ClassFile.of().build(ClassDesc.of("org.dep.DepPoint"), cb -> {
            cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("NATURAL")));
            addDefaultInit(cb);
            cb.withField("x", CD_int, ClassFile.ACC_PUBLIC);
            cb.withField("y", CD_int, ClassFile.ACC_PUBLIC);
        });
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(depJar))) {
            zos.putNextEntry(new ZipEntry("org/dep/MyFlags.class"));
            zos.write(depEnumBytes);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("org/dep/DepPoint.class"));
            zos.write(depPointBytes);
            zos.closeEntry();
        }

        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Path pkg = Files.createDirectories(classesDir.resolve("org/app"));
        ClassDesc outerDesc = ClassDesc.of("org.app.Outer");
        byte[] outerBytes = ClassFile.of().build(outerDesc, cb -> {
            cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("NATURAL")));
            addDefaultInit(cb);
            cb.withField("pt", ClassDesc.of("org.dep.DepPoint"), fb -> {
                fb.withFlags(ClassFile.ACC_PUBLIC);
                fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), byValueAnn())));
            });
            cb.withField("flags", ClassDesc.of("org.dep.MyFlags"), fb -> {
                fb.withFlags(ClassFile.ACC_PUBLIC);
                fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), asAnn("u32"))));
            });
            cb.withField("matrix", CD_int.arrayType().arrayType(), fb -> {
                fb.withFlags(ClassFile.ACC_PUBLIC);
                fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), lengthAnn(5)),
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(),
                                List.of(TypeAnnotation.TypePathComponent.ARRAY), lengthAnn(2)),
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(),
                                List.of(TypeAnnotation.TypePathComponent.ARRAY, TypeAnnotation.TypePathComponent.ARRAY),
                                byValueAnn())));
            });
            // Self-referential pointer must be permitted
            cb.withField("next", outerDesc, ClassFile.ACC_PUBLIC);
        });
        Path outerFile = pkg.resolve("Outer.class");
        Files.write(outerFile, outerBytes);

        runMojo(classesDir, List.of(depJar.toString()), null);

        // Verify constructor is poisoned while fields & annotations remain intact
        try (URLClassLoader loader = new URLClassLoader(new URL[] { classesDir.toUri().toURL() },
                ClassLoader.getPlatformClassLoader())) {
            Class<?> loaded = loader.loadClass("org.app.Outer");
            InvocationTargetException ite = assertThrows(InvocationTargetException.class,
                    () -> loaded.getDeclaredConstructor().newInstance());
            assertInstanceOf(UnsupportedOperationException.class, ite.getCause());
        }

        ClassModel transformed = ClassFile.of().parse(outerFile);
        assertTrue(StructModel.isStructOrUnion(transformed));
        assertEquals(4, transformed.fields().size());

        // Re-running transform must be idempotent
        runMojo(classesDir, List.of(depJar.toString()), null);
    }

    /**
     * Verify illegal {@code @ByValue} embedding cycles across classpath entries are rejected.
     */
    @Test
    public void testByValueCycleRejectedAcrossClasspath() throws Exception {
        Path depDir = Files.createDirectories(tempDir.resolve("dep-classes"));
        Files.createDirectories(depDir.resolve("org/dep"));
        ClassDesc descA = ClassDesc.of("org.app.CycleA");
        ClassDesc descB = ClassDesc.of("org.dep.CycleB");

        Files.write(depDir.resolve("org/dep/CycleB.class"), ClassFile.of().build(descB, cb -> {
            cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("NATURAL")));
            addDefaultInit(cb);
            cb.withField("a", descA, fb -> {
                fb.withFlags(ClassFile.ACC_PUBLIC);
                fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), byValueAnn())));
            });
        }));

        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Files.createDirectories(classesDir.resolve("org/app"));
        Files.write(classesDir.resolve("org/app/CycleA.class"), ClassFile.of().build(descA, cb -> {
            cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("NATURAL")));
            addDefaultInit(cb);
            cb.withField("b", descB, fb -> {
                fb.withFlags(ClassFile.ACC_PUBLIC);
                fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), byValueAnn())));
            });
        }));

        MojoFailureException ex = assertThrows(MojoFailureException.class,
                () -> runMojo(classesDir, List.of(depDir.toString()), null));
        assertTrue(ex.getMessage().contains("Illegal cyclic @ByValue embedding"));
    }

    /**
     * Verify valid {@code EXTERNAL} YAML configuration with multi-platform rules, absent members,
     * and explicit {@code unsupported: true} passes validation.
     */
    @Test
    public void testValidExternalYamlLayouts() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Files.createDirectories(classesDir.resolve("org/app"));
        Files.createDirectories(classesDir.resolve("META-INF/smallrye-ffm"));

        Files.write(classesDir.resolve("org/app/ExtTm.class"), ClassFile.of().build(ClassDesc.of("org.app.ExtTm"), cb -> {
            cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("EXTERNAL")));
            addDefaultInit(cb);
            cb.withField("tm_sec", CD_int, ClassFile.ACC_PUBLIC);
            cb.withField("tm_gmtoff", CD_long, fb -> {
                fb.withFlags(ClassFile.ACC_PUBLIC);
                fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                        TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), asAnn("stdc_long"))));
            });
            cb.withField("tm_zone", CD_String, ClassFile.ACC_PUBLIC);
        }));

        String yaml = """
                structs:
                  org.app.ExtTm:
                    rules:
                      - os: LINUX,MAC
                        cpu: x64,aarch64
                        size: 56
                        members:
                          tm_sec: { offset: 0, as: s32 }
                          tm_gmtoff: { offset: 40, as: stdc_long }
                          tm_zone: { offset: 48, as: ptr }
                      - os: WINDOWS
                        unsupported: true
                """;
        Files.writeString(classesDir.resolve("META-INF/smallrye-ffm/layouts.yaml"), yaml, StandardCharsets.UTF_8);

        runMojo(classesDir, List.of(), null);
    }

    /**
     * Verify that overlapping members in a non-host platform rule (e.g. WINDOWS when building on macOS/Linux)
     * fail build-time validation.
     */
    @Test
    public void testExternalYamlOverlapOnAnyPlatformRejected() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Files.createDirectories(classesDir.resolve("org/app"));
        Files.createDirectories(classesDir.resolve("META-INF/smallrye-ffm"));

        Files.write(classesDir.resolve("org/app/BadExt.class"),
                ClassFile.of().build(ClassDesc.of("org.app.BadExt"), cb -> {
                    cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("EXTERNAL")));
                    addDefaultInit(cb);
                    cb.withField("a", CD_long, ClassFile.ACC_PUBLIC);
                    cb.withField("b", CD_int, ClassFile.ACC_PUBLIC);
                }));

        String yaml = """
                structs:
                  org.app.BadExt:
                    rules:
                      - os: WINDOWS
                        cpu: x64
                        members:
                          a: { offset: 0, as: s64 }
                          b: { offset: 4, as: s32 }
                """;
        Files.writeString(classesDir.resolve("META-INF/smallrye-ffm/layouts.yaml"), yaml, StandardCharsets.UTF_8);

        MojoFailureException ex = assertThrows(MojoFailureException.class,
                () -> runMojo(classesDir, List.of(), null));
        assertTrue(ex.getMessage().contains("Overlapping struct members"));
    }

    /**
     * Verify strategy/YAML mismatches, unaligned offsets, and invalid array annotations are rejected.
     */
    @Test
    public void testStrategyMismatchAndInvalidAnnotationsRejected() throws Exception {
        // NATURAL with YAML entry
        Path dir1 = Files.createDirectories(tempDir.resolve("d1"));
        Files.createDirectories(dir1.resolve("org/app"));
        Files.createDirectories(dir1.resolve("META-INF/smallrye-ffm"));
        Files.write(dir1.resolve("org/app/Nat.class"), ClassFile.of().build(ClassDesc.of("org.app.Nat"), cb -> {
            cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("NATURAL")));
            addDefaultInit(cb);
            cb.withField("x", CD_int, ClassFile.ACC_PUBLIC);
        }));
        Files.writeString(dir1.resolve("META-INF/smallrye-ffm/layouts.yaml"), """
                structs:
                  org.app.Nat:
                    rules:
                      - os: '*'
                        members:
                          x: { offset: 0 }
                """, StandardCharsets.UTF_8);
        assertThrows(MojoFailureException.class, () -> runMojo(dir1, List.of(), null));

        // EXTERNAL without YAML entry
        Path dir2 = Files.createDirectories(tempDir.resolve("d2"));
        Files.createDirectories(dir2.resolve("org/app"));
        Files.write(dir2.resolve("org/app/ExtMissing.class"),
                ClassFile.of().build(ClassDesc.of("org.app.ExtMissing"), cb -> {
                    cb.with(RuntimeInvisibleAnnotationsAttribute.of(unionAnn("EXTERNAL")));
                    addDefaultInit(cb);
                    cb.withField("x", CD_int, ClassFile.ACC_PUBLIC);
                }));
        assertThrows(MojoFailureException.class, () -> runMojo(dir2, List.of(), null));

        // Inline primitive array with @Length but without @ByValue
        Path dir3 = Files.createDirectories(tempDir.resolve("d3"));
        Files.createDirectories(dir3.resolve("org/app"));
        Files.write(dir3.resolve("org/app/MissingByValue.class"),
                ClassFile.of().build(ClassDesc.of("org.app.MissingByValue"), cb -> {
                    cb.with(RuntimeInvisibleAnnotationsAttribute.of(structAnn("NATURAL")));
                    addDefaultInit(cb);
                    cb.withField("arr", CD_int.arrayType(), fb -> {
                        fb.withFlags(ClassFile.ACC_PUBLIC);
                        fb.with(RuntimeInvisibleTypeAnnotationsAttribute.of(
                                TypeAnnotation.of(TypeAnnotation.TargetInfo.ofField(), List.of(), lengthAnn(4))));
                    });
                }));
        MojoFailureException ex3 = assertThrows(MojoFailureException.class, () -> runMojo(dir3, List.of(), null));
        assertTrue(ex3.getMessage().contains("@ByValue"));

        // Union with non-zero offset in YAML
        Path dir4 = Files.createDirectories(tempDir.resolve("d4"));
        Files.createDirectories(dir4.resolve("org/app"));
        Files.createDirectories(dir4.resolve("META-INF/smallrye-ffm"));
        Files.write(dir4.resolve("org/app/ExtUnion.class"),
                ClassFile.of().build(ClassDesc.of("org.app.ExtUnion"), cb -> {
                    cb.with(RuntimeInvisibleAnnotationsAttribute.of(unionAnn("EXTERNAL")));
                    addDefaultInit(cb);
                    cb.withField("i", CD_int, ClassFile.ACC_PUBLIC);
                    cb.withField("l", CD_long, ClassFile.ACC_PUBLIC);
                }));
        Files.writeString(dir4.resolve("META-INF/smallrye-ffm/layouts.yaml"), """
                structs:
                  org.app.ExtUnion:
                    rules:
                      - os: '*'
                        members:
                          i: { offset: 0 }
                          l: { offset: 4 }
                """, StandardCharsets.UTF_8);
        MojoFailureException ex4 = assertThrows(MojoFailureException.class, () -> runMojo(dir4, List.of(), null));
        assertTrue(ex4.getMessage().contains("offset 0"));
        assertFalse(ex4.getMessage().isEmpty());
    }

    private static void addDefaultInit(java.lang.classfile.ClassBuilder cb) {
        cb.withMethod("<init>", MethodTypeDesc.of(CD_void), ClassFile.ACC_PUBLIC, mb -> mb.withCode(code -> {
            code.aload(0);
            code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
            code.return_();
        }));
    }

    private static byte[] buildNativeIntEnum(String name) {
        ClassDesc self = ClassDesc.of(name);
        return ClassFile.of().build(self, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
            cb.withSuperclass(ClassDesc.of("java.lang.Enum"));
            cb.withInterfaceSymbols(CD_NATIVE_INT_VALUED);
        });
    }

    private static Annotation structAnn(String strategy) {
        return Annotation.of(CD_STRUCT,
                AnnotationElement.of("layout", AnnotationValue.ofEnum(CD_LAYOUT_STRATEGY, strategy)));
    }

    private static Annotation unionAnn(String strategy) {
        return Annotation.of(CD_UNION,
                AnnotationElement.of("layout", AnnotationValue.ofEnum(CD_LAYOUT_STRATEGY, strategy)));
    }

    private static Annotation asAnn(String asTypeName) {
        return Annotation.of(CD_AS,
                AnnotationElement.of("value", AnnotationValue.ofEnum(CD_AS_TYPE, asTypeName)));
    }

    private static Annotation byValueAnn() {
        return Annotation.of(CD_BY_VALUE);
    }

    private static Annotation lengthAnn(int value) {
        return Annotation.of(CD_LENGTH, AnnotationElement.of("value", AnnotationValue.ofInt(value)));
    }

    private static void runMojo(Path classesDir, List<String> classpathElements, Path layoutsFile) throws Exception {
        TransformMojo mojo = new TransformMojo();
        mojo.setLog(new SystemStreamLog());
        Field fClasses = TransformMojo.class.getDeclaredField("classesDirectory");
        fClasses.setAccessible(true);
        fClasses.set(mojo, classesDir.toFile());
        Field fCp = TransformMojo.class.getDeclaredField("classpathElements");
        fCp.setAccessible(true);
        fCp.set(mojo, classpathElements);
        if (layoutsFile != null) {
            Field fLayouts = AbstractTransformMojo.class.getDeclaredField("layoutsFile");
            fLayouts.setAccessible(true);
            fLayouts.set(mojo, layoutsFile.toFile());
        }
        mojo.execute();
    }
}
