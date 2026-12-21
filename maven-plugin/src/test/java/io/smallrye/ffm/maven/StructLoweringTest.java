package io.smallrye.ffm.maven;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for Phase 4 {@code SimpleIR} provenance analysis and negative build-time error diagnostics
 * on real {@code javac}-compiled classes.
 */
public final class StructLoweringTest {
    @TempDir
    Path tempDir;

    /**
     * Construct a new instance.
     */
    public StructLoweringTest() {
    }

    /**
     * Verify {@code new StructPoint()} is rejected at build time.
     */
    @Test
    public void testNewStructRejected() throws Exception {
        MojoFailureException ex = assertFailsTransform("NewStruct", """
                package org.test;
                import io.smallrye.ffm.Struct;
                public class NewStruct {
                    @Struct public static class Pt { public int x; }
                    public static void run() {
                        Pt p = new Pt();
                        p.x = 1;
                    }
                }
                """);
        assertTrue(ex.getMessage().contains("Cannot instantiate @Struct/@Union"));
    }

    /**
     * Verify {@code @Struct} types in non-{@code @Link}/{@code @Dispatch} method signatures are rejected.
     */
    @Test
    public void testStructInNonFfmMethodSignatureRejected() throws Exception {
        MojoFailureException exParam = assertFailsTransform("SigParam", """
                package org.test;
                import io.smallrye.ffm.Struct;
                public class SigParam {
                    @Struct public static class Pt { public int x; }
                    public static void helper(Pt p) { }
                }
                """);
        assertTrue(exParam.getMessage().contains("non-@Link/@Dispatch method signatures"));

        MojoFailureException exRet = assertFailsTransform("SigRet", """
                package org.test;
                import io.smallrye.ffm.Struct;
                public class SigRet {
                    @Struct public static class Pt { public int x; }
                    public static Pt helper() { return null; }
                }
                """);
        assertTrue(exRet.getMessage().contains("non-@Link/@Dispatch method signatures"));
    }

    /**
     * Verify uninferrable {@code FFM.allocate(arena)} (e.g. {@code var} / {@code Object}) is rejected.
     */
    @Test
    public void testUninferrableAllocateRejected() throws Exception {
        MojoFailureException ex = assertFailsTransform("Uninferrable", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                public class Uninferrable {
                    public static Object run(Arena a) {
                        var x = FFM.allocate(a);
                        return x;
                    }
                }
                """);
        assertTrue(ex.getMessage().contains("Cannot infer target type for FFM.allocate"));
    }

    /**
     * Verify {@code FFM.allocate(arena, count)} assigned to a scalar struct is rejected.
     */
    @Test
    public void testCountAllocateToScalarStructRejected() throws Exception {
        MojoFailureException ex = assertFailsTransform("ScalarCount", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Struct;
                public class ScalarCount {
                    @Struct public static class Pt { public int x; }
                    public static void run(Arena a) {
                        Pt p = FFM.allocate(a, 5L);
                        p.x = 1;
                    }
                }
                """);
        assertTrue(ex.getMessage().contains("requires an array target type"));
    }

    /**
     * Verify mixing {@code HEAP_ARRAY} and {@code NATIVE_ARRAY} at a CFG join fails at build time.
     */
    @Test
    public void testMixedHeapAndNativeArrayJoinRejected() throws Exception {
        MojoFailureException ex = assertFailsTransform("MixedJoin", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                public class MixedJoin {
                    public static int run(Arena a, boolean cond) {
                        int[] arr = cond ? new int[4] : FFM.allocateInts(a, 4);
                        return arr[0];
                    }
                }
                """);
        assertTrue(ex.getMessage().contains("Incompatible provenance merge"));
    }

    /**
     * Verify passing a {@code STRUCT} or {@code NATIVE_ARRAY} to a non-FFM Java method is rejected.
     */
    @Test
    public void testEscapeToNonFfmMethodRejected() throws Exception {
        MojoFailureException exStruct = assertFailsTransform("EscapeStruct", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Struct;
                public class EscapeStruct {
                    @Struct public static class Pt { public int x; }
                    public static String run(Arena a) {
                        Pt p = FFM.allocate(a);
                        return String.valueOf(p);
                    }
                }
                """);
        assertTrue(exStruct.getMessage().contains("Cannot pass @Struct/@Union or native array to non-FFM method"));

        MojoFailureException exNativeArr = assertFailsTransform("EscapeArr", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                public class EscapeArr {
                    public static void sink(int[] a) {}
                    public static void run(Arena arena) {
                        int[] arr = FFM.allocateInts(arena, 4);
                        sink(arr);
                    }
                }
                """);
        assertTrue(exNativeArr.getMessage().contains("Cannot pass @Struct/@Union or native array to non-FFM method"));
    }

    /**
     * Verify storing a struct into a non-struct field, {@code instanceof} on a struct,
     * {@code .length} on an unsized native array, {@code FFM.segment(heapArray)}, and reassigning
     * an inline {@code @Length} array field are all rejected at build time.
     */
    @Test
    public void testOtherInvalidOperationsRejected() throws Exception {
        MojoFailureException exField = assertFailsTransform("StoreInJavaField", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Struct;
                public class StoreInJavaField {
                    @Struct public static class Pt { public int x; }
                    Object holder;
                    public void run(Arena a) {
                        Pt p = FFM.allocate(a);
                        this.holder = p;
                    }
                }
                """);
        assertTrue(exField.getMessage().contains("Cannot store @Struct/@Union"));

        MojoFailureException exInst = assertFailsTransform("InstOf", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Struct;
                public class InstOf {
                    @Struct public static class Pt { public int x; }
                    public static boolean run(Arena a) {
                        Pt p = FFM.allocate(a);
                        return ((Object) p) instanceof Pt;
                    }
                }
                """);
        assertTrue(exInst.getMessage().contains("instanceof is not supported"));

        MojoFailureException exLen = assertFailsTransform("UnsizedLen", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                public class UnsizedLen {
                    public static int run(Arena a) {
                        int[] arr = FFM.allocateInts(a, 4);
                        return arr.length;
                    }
                }
                """);
        assertTrue(exLen.getMessage().contains("unsized native array"));

        MojoFailureException exSeg = assertFailsTransform("SegOnHeap", """
                package org.test;
                import java.lang.foreign.MemorySegment;
                import io.smallrye.ffm.FFM;
                public class SegOnHeap {
                    public static MemorySegment run() {
                        int[] arr = new int[4];
                        return FFM.segment(arr);
                    }
                }
                """);
        assertTrue(exSeg.getMessage().contains("FFM.segment(...) requires a @Struct/@Union or native array"));

        MojoFailureException exInlineAssign = assertFailsTransform("InlineAssign", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.ByValue;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Length;
                import io.smallrye.ffm.Struct;
                public class InlineAssign {
                    @Struct public static class S { public @ByValue int @Length(4) [] vals; }
                    public static void run(Arena a) {
                        S s = FFM.allocate(a);
                        s.vals = FFM.allocateInts(a, 4);
                    }
                }
                """);
        assertTrue(exInlineAssign.getMessage().contains("Cannot reassign inline @Length array field"));
    }

    /**
     * Verify passing a {@code NATIVE_ARRAY} to a {@code @Link} {@code T[]} parameter or passing
     * the wrong {@code @Struct} type to a {@code @Link} parameter is rejected at build time.
     */
    @Test
    public void testNativeArrayAndWrongStructToLinkRejected() throws Exception {
        MojoFailureException exNativeArr = assertFailsTransform("NativeArrToLink", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Link;
                public class NativeArrToLink {
                    @Link public static native void takesInts(int[] p);
                    public static void run(Arena a) {
                        int[] arr = FFM.allocateInts(a, 4);
                        takesInts(arr);
                    }
                }
                """);
        assertTrue(exNativeArr.getMessage().contains("Cannot pass native array to @Link/@Dispatch array parameter"));

        MojoFailureException exWrongStruct = assertFailsTransform("WrongStructToLink", """
                package org.test;
                import java.lang.foreign.Arena;
                import io.smallrye.ffm.FFM;
                import io.smallrye.ffm.Link;
                import io.smallrye.ffm.Struct;
                public class WrongStructToLink {
                    @Struct public static class A { public int x; }
                    @Struct public static class B { public int y; }
                    @Link public static native void takesA(A a);
                    public static void run(Arena arena) {
                        B b = FFM.allocate(arena);
                        takesA((A) (Object) b);
                    }
                }
                """);
        assertTrue(exWrongStruct.getMessage().contains("Incompatible")
                || exWrongStruct.getMessage().contains("Cannot pass"));
    }

    private MojoFailureException assertFailsTransform(String simpleName, String source) throws Exception {
        Path caseDir = Files.createDirectories(tempDir.resolve(simpleName));
        Path stubsDir = ensureStubs();
        Path srcDir = Files.createDirectories(caseDir.resolve("src"));
        Path clsDir = Files.createDirectories(caseDir.resolve("classes"));
        Path javaFile = srcDir.resolve(simpleName + ".java");
        Files.writeString(javaFile, source, StandardCharsets.UTF_8);
        compile(List.of(javaFile), clsDir, List.of(stubsDir));
        return assertThrows(MojoFailureException.class, () -> runMojo(clsDir, List.of(stubsDir.toString())));
    }

    private Path ensureStubs() throws Exception {
        Path stubsSrc = tempDir.resolve("stubs-src");
        Path stubsCls = tempDir.resolve("stubs-classes");
        if (Files.isDirectory(stubsCls)) {
            return stubsCls;
        }
        Files.createDirectories(stubsSrc.resolve("io/smallrye/ffm"));
        Files.createDirectories(stubsCls);
        List<Path> files = new ArrayList<>();
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/LayoutStrategy.java", """
                package io.smallrye.ffm;
                public enum LayoutStrategy { NATURAL, EXTERNAL }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/Struct.java", """
                package io.smallrye.ffm;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS) @Target(ElementType.TYPE)
                public @interface Struct { LayoutStrategy layout() default LayoutStrategy.NATURAL; }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/Union.java", """
                package io.smallrye.ffm;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS) @Target(ElementType.TYPE)
                public @interface Union { LayoutStrategy layout() default LayoutStrategy.NATURAL; }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/Link.java", """
                package io.smallrye.ffm;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS) @Target(ElementType.METHOD)
                public @interface Link { String name() default ""; }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/ByValue.java", """
                package io.smallrye.ffm;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS) @Target(ElementType.TYPE_USE)
                public @interface ByValue {}
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/Length.java", """
                package io.smallrye.ffm;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS) @Target(ElementType.TYPE_USE)
                public @interface Length { long value(); }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/AsType.java", """
                package io.smallrye.ffm;
                public enum AsType { s32, u32, stdc_int, ptr }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/As.java", """
                package io.smallrye.ffm;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS) @Target({ElementType.METHOD, ElementType.TYPE_USE})
                public @interface As { AsType value(); }
                """));
        files.add(writeStub(stubsSrc, "io/smallrye/ffm/FFM.java", """
                package io.smallrye.ffm;
                import java.lang.foreign.*;
                public final class FFM {
                    private FFM() {}
                    public static <T> T allocate(SegmentAllocator a) { return null; }
                    public static <T> T allocate() { return null; }
                    public static <T> T allocate(SegmentAllocator a, long c) { return null; }
                    public static <T> T allocate(long c) { return null; }
                    public static int[] allocateInts(SegmentAllocator a, long c) { return null; }
                    public static <T> T as(MemorySegment seg) { return null; }
                    public static MemorySegment segment(Object o) { return null; }
                }
                """));
        compile(files, stubsCls, List.of());
        return stubsCls;
    }

    private static Path writeStub(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private static void compile(List<Path> files, Path outDir, List<Path> classpath) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diags, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> cu = fm.getJavaFileObjectsFromPaths(files);
            List<String> opts = new ArrayList<>();
            opts.add("-g");
            opts.add("-d");
            opts.add(outDir.toString());
            if (!classpath.isEmpty()) {
                opts.add("-cp");
                opts.add(String.join(System.getProperty("path.separator"),
                        classpath.stream().map(Path::toString).toList()));
            }
            Boolean ok = compiler.getTask(null, fm, diags, opts, null, cu).call();
            if (!Boolean.TRUE.equals(ok)) {
                StringBuilder sb = new StringBuilder("javac failed:\n");
                for (Diagnostic<?> d : diags.getDiagnostics()) {
                    sb.append(d).append('\n');
                }
                throw new AssertionError(sb.toString());
            }
        }
    }

    private static void runMojo(Path classesDir, List<String> classpathElements) throws Exception {
        TransformMojo mojo = new TransformMojo();
        mojo.setLog(new SystemStreamLog());
        Field fClasses = TransformMojo.class.getDeclaredField("classesDirectory");
        fClasses.setAccessible(true);
        fClasses.set(mojo, classesDir.toFile());
        Field fCp = TransformMojo.class.getDeclaredField("classpathElements");
        fCp.setAccessible(true);
        fCp.set(mojo, classpathElements);
        mojo.execute();
    }
}
