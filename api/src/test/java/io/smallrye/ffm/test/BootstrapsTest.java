package io.smallrye.ffm.test;

import static java.lang.invoke.MethodHandles.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

import java.lang.foreign.Arena;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.SequenceLayout;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.UnionLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.smallrye.common.cpu.CPU;
import io.smallrye.common.os.OS;
import io.smallrye.ffm.AsType;
import io.smallrye.ffm.Bootstraps;
import io.smallrye.ffm.Critical;
import io.smallrye.ffm.Errno;
import io.smallrye.ffm.ErrnoConsumer;
import io.smallrye.ffm.FFM;
import io.smallrye.ffm.In;
import io.smallrye.ffm.Lib;
import io.smallrye.ffm.Link;
import io.smallrye.ffm.Out;

public final class BootstrapsTest {
    public BootstrapsTest() {
    }

    @Test
    public void testBadLinkage() {
        CallSite cs = Bootstraps.linkSymbol(lookup(), "non-existent", MethodType.methodType(MemorySegment.class),
                Linker.nativeLinker().defaultLookup());
        assertThrows(UnsatisfiedLinkError.class, () -> cs.getTarget().invoke());
    }

    @Test
    public void testGoodLinkage() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        SymbolLookup symbolLookup = Linker.nativeLinker().defaultLookup();
        // use libc's "tan" function
        Optional<MemorySegment> tan = symbolLookup.find("tan");
        assumeTrue(tan.isPresent());
        // link it
        CallSite cs = Bootstraps.linkSymbol(lookup(), "tan", MethodType.methodType(MemorySegment.class), symbolLookup);
        MemorySegment seg = (MemorySegment) cs.getTarget().invoke();
        assertEquals(seg.address(), tan.get().address());
    }

    @Test
    public void testWindowsLib() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        assumeTrue(OS.current() == OS.WINDOWS);
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup kernel32 = Bootstraps.libraryLookup(lookup(), "kernel32", SymbolLookup.class, arena,
                    Bootstraps.emptySymbolLookup(lookup(), "_", SymbolLookup.class));
            Optional<MemorySegment> getComputerNameW = kernel32.find("GetComputerNameW");
            assertTrue(getComputerNameW.isPresent());
        }
        // now run an actual function
        char[] chars = new char[512];
        int[] lenBuf = new int[1];
        lenBuf[0] = chars.length;
        boolean res = GetComputerNameW(chars, lenBuf);
        // if there's no host name, it's not worth failing the test
        assumeTrue(res);
        System.out.println("The computer name is: " + new String(chars, 0, lenBuf[0]));
    }

    @Test
    public void testLibLinking() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        boolean zlibFound = false;
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup.libraryLookup(System.mapLibraryName("z"), arena);
            zlibFound = true;
        } catch (IllegalArgumentException ignored) {
        }
        assumeTrue(zlibFound);
        System.out.println("Zlib version is: " + zlibVersion());
    }

    @Test
    public void testDowncall() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        SymbolLookup symbolLookup = Linker.nativeLinker().defaultLookup();
        // use libc's "tan" function
        Optional<MemorySegment> tan = symbolLookup.find("tan");
        assumeTrue(tan.isPresent());
        // make the downcall handle
        CallSite callSite = Bootstraps.downcall(lookup(), "(D)D",
                MethodType.methodType(double.class, MemorySegment.class, double.class));
        // handle for (double)double (accepts function pointer as first argument)
        MethodHandle tanHandle = callSite.getTarget();
        assertEquals(0.0, (double) tanHandle.invokeExact(tan.get(), 0.0));
        assertTrue(Double.isNaN((double) tanHandle.invokeExact(tan.get(), Double.POSITIVE_INFINITY)));
        // try some narrowing and widening conversions
        Bootstraps.downcall(lookup(), "(D)D", MethodType.methodType(float.class, MemorySegment.class, float.class));
        Bootstraps.downcall(lookup(), "(D)D", MethodType.methodType(int.class, MemorySegment.class, char.class));
        Bootstraps.downcall(lookup(), "(F)F", MethodType.methodType(double.class, MemorySegment.class, double.class));
    }

    @Test
    public void testDowncallCapture() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        MethodType expectedType = MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class);
        CallSite cs = Bootstraps.downcall(lookup(), "e(sI)sI", expectedType);
        assertEquals(expectedType, cs.getTarget().type());
    }

    @Test
    public void testDowncallVariadic() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        // the marker sits after the last fixed argument; here no variadic arguments are passed
        MethodType expectedType = MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class);
        CallSite cs = Bootstraps.downcall(lookup(), "(*sI~)sI", expectedType);
        assertEquals(expectedType, cs.getTarget().type());
    }

    @Test
    public void testDowncallErrnoT() {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        MethodType intType = MethodType.methodType(int.class, MemorySegment.class, int.class);
        assertEquals(intType, Bootstraps.downcall(lookup(), "(sI)e", intType).getTarget().type());
        assertEquals(intType, Bootstraps.downcall(lookup(), "(e)e", intType).getTarget().type());
        MethodType longType = MethodType.methodType(long.class, MemorySegment.class, long.class);
        assertEquals(longType, Bootstraps.downcall(lookup(), "(e)e", longType).getTarget().type());
        MethodType errnoType = MethodType.methodType(Errno.class, MemorySegment.class, Errno.class);
        assertEquals(errnoType, Bootstraps.downcall(lookup(), "(e)e", errnoType).getTarget().type());
    }

    @Test
    public void testDowncallWcharT() {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        MethodType intType = MethodType.methodType(int.class, MemorySegment.class, int.class);
        assertEquals(intType, Bootstraps.downcall(lookup(), "(w)w", intType).getTarget().type());
        MethodType longType = MethodType.methodType(long.class, MemorySegment.class, long.class);
        assertEquals(longType, Bootstraps.downcall(lookup(), "(w)w", longType).getTarget().type());
        MethodType charType = MethodType.methodType(char.class, MemorySegment.class, char.class);
        assertEquals(charType, Bootstraps.downcall(lookup(), "(w)w", charType).getTarget().type());
        MethodType variadicIntType = MethodType.methodType(int.class, MemorySegment.class, int.class);
        assertEquals(variadicIntType, Bootstraps.downcall(lookup(), "(~w)w", variadicIntType).getTarget().type());
        if (OS.current() == OS.LINUX && "aarch64".equals(System.getProperty("os.arch"))) {
            assertFalse(AsType.stdc_wchar_t.isSigned());
        } else if (OS.current() == OS.MAC) {
            assertTrue(AsType.stdc_wchar_t.isSigned());
        } else if (OS.current() == OS.WINDOWS) {
            assertFalse(AsType.stdc_wchar_t.isSigned());
        }
    }

    @Test
    public void testDowncallInvalidDescriptors() {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        MethodType voidType = MethodType.methodType(void.class, MemorySegment.class);
        for (String bad : new String[] {
                "", "(", "()", "(u", "(u)", "(u))V", "(uX)V",
                "()u", "()uX", "()X", "()VV", "()sIsI", "(~sI~sI)V"
        }) {
            assertThrows(IllegalArgumentException.class, () -> Bootstraps.downcall(lookup(), bad, voidType), bad);
        }
        assertThrows(WrongMethodTypeException.class, () -> Bootstraps.downcall(lookup(), "(sI)V", voidType));
        assertThrows(WrongMethodTypeException.class, () -> Bootstraps.downcall(lookup(), "e()V", voidType));
    }

    @Test
    public void testStorageLayouts() {
        assertEquals(ValueLayout.JAVA_BYTE, Bootstraps.storageLayoutOf(AsType.u8));
        assertEquals(ValueLayout.JAVA_BYTE, Bootstraps.storageLayoutOf(AsType.s8));
        assertEquals(ValueLayout.JAVA_CHAR, Bootstraps.storageLayoutOf(AsType.u16));
        assertEquals(ValueLayout.JAVA_SHORT, Bootstraps.storageLayoutOf(AsType.s16));
        assertEquals(ValueLayout.JAVA_INT, Bootstraps.storageLayoutOf(AsType.u32));
        assertEquals(ValueLayout.JAVA_INT, Bootstraps.storageLayoutOf(AsType.s32));
        assertEquals(ValueLayout.JAVA_LONG, Bootstraps.storageLayoutOf(AsType.u64));
        assertEquals(ValueLayout.JAVA_LONG, Bootstraps.storageLayoutOf(AsType.s64));
        assertEquals(ValueLayout.JAVA_BOOLEAN, Bootstraps.storageLayoutOf(AsType.stdc_bool));
        assertEquals(ValueLayout.ADDRESS, Bootstraps.storageLayoutOf(AsType.ptr));

        ValueLayout packedInt = Bootstraps.storageLayout(lookup(), "f", ValueLayout.class, "s32", 1L);
        assertEquals(4L, packedInt.byteSize());
        assertEquals(1L, packedInt.byteAlignment());
        assertEquals(Optional.of("f"), packedInt.name());

        assertThrows(IllegalArgumentException.class, () -> Bootstraps.storageLayoutOf(AsType.void_));
    }

    @Test
    public void testNaturalStructAndUnionLayouts() {
        StructLayout sl = Bootstraps.naturalStructLayout(lookup(), "my_struct", StructLayout.class,
                Bootstraps.storageLayout(lookup(), "a", ValueLayout.class, "u8"),
                Bootstraps.storageLayout(lookup(), "b", ValueLayout.class, "s32"),
                Bootstraps.storageLayout(lookup(), "c", ValueLayout.class, "s8"));
        assertEquals(0L, sl.byteOffset(MemoryLayout.PathElement.groupElement("a")));
        assertEquals(4L, sl.byteOffset(MemoryLayout.PathElement.groupElement("b")));
        assertEquals(8L, sl.byteOffset(MemoryLayout.PathElement.groupElement("c")));
        // tail-padded to 12 bytes (multiple of 4-byte alignment)
        assertEquals(12L, sl.byteSize());
        assertEquals(4L, sl.byteAlignment());
        assertEquals(24L, MemoryLayout.sequenceLayout(2L, sl).byteSize());

        UnionLayout ul = Bootstraps.naturalUnionLayout(lookup(), "my_union", UnionLayout.class,
                Bootstraps.storageLayout(lookup(), "i", ValueLayout.class, "s32"),
                Bootstraps.sequenceLayout(lookup(), "bytes", SequenceLayout.class, 5L, ValueLayout.JAVA_BYTE));
        // 5-byte array + 4-byte int -> padded to 8 bytes (multiple of 4-byte alignment)
        assertEquals(8L, ul.byteSize());
        assertEquals(4L, ul.byteAlignment());
        assertEquals(16L, MemoryLayout.sequenceLayout(2L, ul).byteSize());
    }

    @Test
    public void testPlatformLayoutAndOffsets() {
        String currentOs = OS.current().name();
        String currentCpu = CPU.host().name();
        StructLayout l1 = Bootstraps.naturalStructLayout(lookup(), "l1", StructLayout.class,
                Bootstraps.storageLayout(lookup(), "x", ValueLayout.class, "s32"));
        StructLayout l2 = Bootstraps.naturalStructLayout(lookup(), "l2", StructLayout.class,
                Bootstraps.storageLayout(lookup(), "y", ValueLayout.class, "s64"));

        // First-match rule wins
        MemoryLayout matched = Bootstraps.platformLayout(lookup(), "_", MemoryLayout.class,
                "os=" + currentOs + ";cpu=" + currentCpu, l1,
                "*", l2);
        assertSame(l1, matched);
        assertSame(l1, Bootstraps.requireLayout(matched, "TestStruct"));
        assertEquals(0L, Bootstraps.fieldOffset(lookup(), "x", Long.class, matched));
        assertEquals(0L, Bootstraps.requireOffset(0L, "TestStruct.x"));
        assertEquals(-1L, Bootstraps.fieldOffset(lookup(), "missing", Long.class, matched));
        assertThrows(UnsupportedOperationException.class,
                () -> Bootstraps.requireOffset(-1L, "TestStruct.missing"));

        // Explicit exclusion rule returning null stops before fallback
        MemoryLayout excluded = Bootstraps.platformLayout(lookup(), "_", MemoryLayout.class,
                "os=" + currentOs + ";cpu=" + currentCpu, null,
                "*", l2);
        assertNull(excluded);
        assertThrows(UnsupportedOperationException.class, () -> Bootstraps.requireLayout(excluded, "TestStruct"));

        // Negation matcher
        MemoryLayout negated = Bootstraps.platformLayout(lookup(), "_", MemoryLayout.class,
                "os=!" + currentOs, l1,
                "*", l2);
        assertSame(l2, negated);
    }

    @Test
    public void testStructAndArrayAccessors() throws Throwable {
        StructLayout layout = Bootstraps.naturalStructLayout(lookup(), "s", StructLayout.class,
                Bootstraps.storageLayout(lookup(), "flags", ValueLayout.class, "u8"),
                Bootstraps.storageLayout(lookup(), "count", ValueLayout.class, "u32"),
                Bootstraps.storageLayout(lookup(), "err", ValueLayout.class, "stdc_int"),
                Bootstraps.storageLayout(lookup(), "name", ValueLayout.class, "ptr"),
                Bootstraps.storageLayout(lookup(), "packed", ValueLayout.class, "s32", 1L));

        MethodHandle setFlags = Bootstraps.structSet(lookup(), "flags",
                MethodType.methodType(void.class, MemorySegment.class, int.class), layout, "u8").getTarget();
        MethodHandle getFlags = Bootstraps.structGet(lookup(), "flags",
                MethodType.methodType(int.class, MemorySegment.class), layout, "u8").getTarget();
        MethodHandle setCount = Bootstraps.structSet(lookup(), "count",
                MethodType.methodType(void.class, MemorySegment.class, long.class), layout, "u32").getTarget();
        MethodHandle getCount = Bootstraps.structGet(lookup(), "count",
                MethodType.methodType(long.class, MemorySegment.class), layout, "u32").getTarget();
        MethodHandle setErr = Bootstraps.structSet(lookup(), "err",
                MethodType.methodType(void.class, MemorySegment.class, Errno.class), layout, "stdc_int").getTarget();
        MethodHandle getErr = Bootstraps.structGet(lookup(), "err",
                MethodType.methodType(Errno.class, MemorySegment.class), layout, "stdc_int").getTarget();
        MethodHandle setName = Bootstraps.structSet(lookup(), "name",
                MethodType.methodType(void.class, MemorySegment.class, String.class), layout, "ptr").getTarget();
        MethodHandle getName = Bootstraps.structGet(lookup(), "name",
                MethodType.methodType(String.class, MemorySegment.class), layout, "ptr").getTarget();
        MethodHandle missingGet = Bootstraps.structGet(lookup(), "absent",
                MethodType.methodType(int.class, MemorySegment.class), layout, "s32").getTarget();
        MethodHandle unsupportedGet = Bootstraps.structGet(lookup(), "flags",
                MethodType.methodType(int.class, MemorySegment.class), null, "u8").getTarget();

        MethodHandle arrSetU8 = Bootstraps.arraySet(lookup(), "u8",
                MethodType.methodType(void.class, MemorySegment.class, long.class, int.class)).getTarget();
        MethodHandle arrGetU8 = Bootstraps.arrayGet(lookup(), "u8",
                MethodType.methodType(int.class, MemorySegment.class, long.class)).getTarget();

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(layout);
            setFlags.invokeExact(seg, 0xFF);
            assertEquals(0xFF, (int) getFlags.invokeExact(seg));
            setCount.invokeExact(seg, 0xFFFF_FFFFL);
            assertEquals(0xFFFF_FFFFL, (long) getCount.invokeExact(seg));
            setErr.invokeExact(seg, Errno.EINVAL);
            assertEquals(Errno.EINVAL, (Errno) getErr.invokeExact(seg));

            setName.invokeExact(seg, (String) null);
            assertNull((String) getName.invokeExact(seg));
            setName.invokeExact(seg, "hello");
            assertEquals("hello", (String) getName.invokeExact(seg));

            assertThrows(UnsupportedOperationException.class, () -> {
                int ignored = (int) missingGet.invokeExact(seg);
            });
            assertThrows(UnsupportedOperationException.class, () -> {
                int ignored = (int) unsupportedGet.invokeExact(seg);
            });

            MemorySegment arr = arena.allocate(ValueLayout.JAVA_BYTE, 4L);
            arrSetU8.invokeExact(arr, 2L, 200);
            assertEquals(200, (int) arrGetU8.invokeExact(arr, 2L));
        }

        InvocationTargetException ite1 = assertThrows(InvocationTargetException.class,
                () -> FFM.class.getDeclaredMethod("allocate").invoke(null));
        assertInstanceOf(UnsupportedOperationException.class, ite1.getCause());
        InvocationTargetException ite2 = assertThrows(InvocationTargetException.class,
                () -> FFM.class.getDeclaredMethod("allocateInts", long.class).invoke(null, 4L));
        assertInstanceOf(UnsupportedOperationException.class, ite2.getCause());
    }

    @Test
    public void testDowncallGroupLayouts() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        StructLayout pairLayout = Bootstraps.naturalStructLayout(lookup(), "pair", StructLayout.class,
                Bootstraps.storageLayout(lookup(), "a", ValueLayout.class, "s32"),
                Bootstraps.storageLayout(lookup(), "b", ValueLayout.class, "s64"));

        // Upcall stub: (pair) -> pair (with a+1, b+2)
        MethodHandle upTarget = lookup().findStatic(BootstrapsTest.class, "bumpPairUpcall",
                MethodType.methodType(MemorySegment.class, MemorySegment.class));
        MemorySegment fn = java.lang.foreign.Linker.nativeLinker().upcallStub(
                upTarget,
                java.lang.foreign.FunctionDescriptor.of(pairLayout, pairLayout),
                Arena.ofAuto());

        MethodHandle downcall = Bootstraps.downcall(lookup(), "(G)G",
                MethodType.methodType(MemorySegment.class, MemorySegment.class,
                        SegmentAllocator.class, MemorySegment.class),
                pairLayout, pairLayout).getTarget();

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment in = arena.allocate(pairLayout);
            in.set(ValueLayout.JAVA_INT, 0L, 10);
            in.set(ValueLayout.JAVA_LONG, 8L, 100L);
            MemorySegment out = (MemorySegment) downcall.invokeExact(fn, (SegmentAllocator) arena, in);
            assertEquals(11, out.get(ValueLayout.JAVA_INT, 0L));
            assertEquals(102L, out.get(ValueLayout.JAVA_LONG, 8L));
        }

        // Null GroupLayout (unsupported platform) throws UnsupportedOperationException on invocation
        MethodHandle unsupported = Bootstraps.downcall(lookup(), "(G)V",
                MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class),
                new MemoryLayout[] { null }).getTarget();
        assertThrows(UnsupportedOperationException.class, () -> {
            unsupported.invokeExact(MemorySegment.NULL, MemorySegment.NULL);
        });
    }

    @SuppressWarnings("unused")
    private static MemorySegment bumpPair(SegmentAllocator alloc, MemorySegment in) {
        MemorySegment out = alloc.allocate(in.byteSize(), 8L);
        out.set(ValueLayout.JAVA_INT, 0L, in.get(ValueLayout.JAVA_INT, 0L) + 1);
        out.set(ValueLayout.JAVA_LONG, 8L, in.get(ValueLayout.JAVA_LONG, 8L) + 2L);
        return out;
    }

    @SuppressWarnings("unused")
    private static MemorySegment bumpPairUpcall(MemorySegment in) {
        return bumpPair(Arena.ofAuto(), in);
    }

    @Test
    public void testLinkFailure() throws Throwable {
        assumeTrue(BootstrapsTest.class.getModule().isNativeAccessEnabled());
        assertThrows(UnsatisfiedLinkError.class, BootstrapsTest::non_existing_function);
    }

    @Test
    public void testNoNativeAccessRequiredForBootstrapsInitOrCallerAttributedErrno() throws Exception {
        String javaBin = ProcessHandle.current().info().command().orElse(null);
        String modulePath = System.getProperty("jdk.module.path");
        assumeTrue(javaBin != null && modulePath != null);

        runProbe(javaBin, modulePath, false, "init");
        runProbe(javaBin, modulePath, true, "errno");
    }

    private static void runProbe(String javaBin, String modulePath, boolean enableTestNativeAccess, String mode)
            throws Exception {
        ProcessBuilder pb = enableTestNativeAccess
                ? new ProcessBuilder(javaBin, "--illegal-native-access=deny",
                        "--enable-native-access=io.smallrye.ffm.test",
                        "-p", modulePath, "-m", "io.smallrye.ffm.test/" + NativeAccessProbe.class.getName(), mode)
                : new ProcessBuilder(javaBin, "--illegal-native-access=deny",
                        "-p", modulePath, "-m", "io.smallrye.ffm.test/" + NativeAccessProbe.class.getName(), mode);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "Probe '" + mode + "' failed:\n" + output);
    }

    /**
     * Standalone probe invoked in a fresh JVM to verify native-access restrictions on {@code io.smallrye.ffm}.
     */
    public static final class NativeAccessProbe {
        private NativeAccessProbe() {
        }

        /**
         * Probe entry point.
         *
         * @param args mode ({@code "init"} or {@code "errno"})
         */
        public static void main(String[] args) {
            if (args[0].equals("init")) {
                assertFalse(Bootstraps.class.getModule().isNativeAccessEnabled());
                assertNotNull(AsType.s32);
                assertEquals(ValueLayout.JAVA_INT, Bootstraps.valueLayout(lookup(), "_", ValueLayout.class, "JAVA_INT"));
            } else if (args[0].equals("errno")) {
                assertFalse(Bootstraps.class.getModule().isNativeAccessEnabled());
                AtomicReference<Errno> captured = new AtomicReference<>();
                double res = strtod("1.18973e+4932", MemorySegment.NULL, captured::set);
                assertTrue(Double.isInfinite(res));
                assertEquals(Errno.ERANGE, captured.get());
            } else {
                throw new IllegalArgumentException(args[0]);
            }
        }

        @Link
        private static native double strtod(String strVal, @Out MemorySegment endPtr, ErrnoConsumer errnoConsumer);
    }

    @Link
    private static native void non_existing_function();

    @Link
    @Lib("kernel32")
    @Critical(heap = true)
    private static native boolean GetComputerNameW(@Out char[] buffer, @In @Out int[] lenPtr);

    @Link
    @Lib("z")
    private static native String zlibVersion();
}
