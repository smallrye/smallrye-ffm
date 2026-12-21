package io.smallrye.ffm.test;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.UnionLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import org.junit.jupiter.api.Test;

import io.smallrye.ffm.ByValue;
import io.smallrye.ffm.Dispatch;
import io.smallrye.ffm.Errno;
import io.smallrye.ffm.ErrnoConsumer;
import io.smallrye.ffm.FFM;
import io.smallrye.ffm.In;
import io.smallrye.ffm.Link;
import io.smallrye.ffm.Out;
import io.smallrye.ffm.Return;
import io.smallrye.ffm.Struct;
import io.smallrye.ffm.Union;

/**
 * End-to-end runtime tests for Phase 5 {@code @Link}/{@code @Dispatch} integration with
 * {@code @Struct}, {@code @Union}, {@code @ByValue}, {@code @Return}, and {@code @In}/{@code @Out Struct[]}.
 */
public final class StructDowncallTest {

    /**
     * Construct a new instance.
     */
    public StructDowncallTest() {
    }

    /**
     * Small 16-byte struct (fits in 2 registers on 64-bit ABIs).
     */
    @Struct
    public static class Pair {
        public int first;
        public long second;
    }

    /**
     * Larger 32-byte struct (passed/returned via sret buffer on 64-bit ABIs).
     */
    @Struct
    public static class Quad {
        public long a;
        public long b;
        public long c;
        public long d;
    }

    /**
     * Union type for by-value union passing and returning.
     */
    @Union
    public static class IntOrLong {
        public int i;
        public long l;
    }

    /**
     * Linked list node for pointer-to-pointer {@code @Out Node[]} and recursive traversal.
     */
    @Struct
    public static class Node {
        public int value;
        public Node next;
    }

    // ---- Upcall stub targets simulating C functions ----

    @SuppressWarnings("unused")
    private static MemorySegment echoPtr(MemorySegment ptr) {
        return ptr;
    }

    @SuppressWarnings("unused")
    private static void populateListStub(MemorySegment outPtrPtr) {
        // Build a 2-node list in auto arena and write head into *outPtrPtr
        Arena auto = Arena.ofAuto();
        MemorySegment n2 = auto.allocate(16);
        n2.set(JAVA_INT, 0L, 20);
        n2.set(ADDRESS, 8L, MemorySegment.NULL);

        MemorySegment n1 = auto.allocate(16);
        n1.set(JAVA_INT, 0L, 10);
        n1.set(ADDRESS, 8L, n2);

        outPtrPtr.reinterpret(ADDRESS.byteSize()).set(ADDRESS, 0L, n1);
    }

    @SuppressWarnings("unused")
    private static int sumPtrArrayStub(MemorySegment ptrArray, int count) {
        MemorySegment buf = ptrArray.reinterpret(count * ADDRESS.byteSize());
        int sum = 0;
        for (int i = 0; i < count; i++) {
            MemorySegment elem = buf.getAtIndex(ADDRESS, i);
            if (elem.address() != 0L) {
                sum += elem.reinterpret(4).get(JAVA_INT, 0L);
            }
        }
        return sum;
    }

    @SuppressWarnings("unused")
    private static long sumPairByValStub(MemorySegment pairSeg) {
        return pairSeg.get(JAVA_INT, 0L) + pairSeg.get(JAVA_LONG, 8L);
    }

    @SuppressWarnings("unused")
    private static MemorySegment makePairByValStub(int first, long second) {
        MemorySegment seg = Arena.ofAuto().allocate(16);
        seg.set(JAVA_INT, 0L, first);
        seg.set(JAVA_LONG, 8L, second);
        return seg;
    }

    @SuppressWarnings("unused")
    private static long sumQuadByValStub(MemorySegment quadSeg) {
        return quadSeg.get(JAVA_LONG, 0L) + quadSeg.get(JAVA_LONG, 8L)
                + quadSeg.get(JAVA_LONG, 16L) + quadSeg.get(JAVA_LONG, 24L);
    }

    @SuppressWarnings("unused")
    private static MemorySegment makeQuadByValStub(long a, long b, long c, long d) {
        MemorySegment seg = Arena.ofAuto().allocate(32);
        seg.set(JAVA_LONG, 0L, a);
        seg.set(JAVA_LONG, 8L, b);
        seg.set(JAVA_LONG, 16L, c);
        seg.set(JAVA_LONG, 24L, d);
        return seg;
    }

    @SuppressWarnings("unused")
    private static MemorySegment flipUnionStub(MemorySegment uSeg) {
        MemorySegment out = Arena.ofAuto().allocate(8);
        out.set(JAVA_LONG, 0L, uSeg.get(JAVA_LONG, 0L) ^ 0xFFL);
        return out;
    }

    @SuppressWarnings("unused")
    private static int getPairFirstOverload(MemorySegment p) {
        return p.reinterpret(16).get(JAVA_INT, 0L);
    }

    @SuppressWarnings("unused")
    private static long getQuadAOverload(MemorySegment q) {
        return q.reinterpret(32).get(JAVA_LONG, 0L);
    }

    private static final MemorySegment ECHO_PTR_FN;
    private static final MemorySegment POPULATE_LIST_FN;
    private static final MemorySegment SUM_PTR_ARRAY_FN;
    private static final MemorySegment SUM_PAIR_BYVAL_FN;
    private static final MemorySegment MAKE_PAIR_BYVAL_FN;
    private static final MemorySegment SUM_QUAD_BYVAL_FN;
    private static final MemorySegment MAKE_QUAD_BYVAL_FN;
    private static final MemorySegment FLIP_UNION_FN;
    private static final MemorySegment OVERLOAD_PAIR_FN;
    private static final MemorySegment OVERLOAD_QUAD_FN;

    static {
        try {
            Linker linker = Linker.nativeLinker();
            MethodHandles.Lookup l = MethodHandles.lookup();
            StructLayout pairLayout = (StructLayout) FFM.layout(Pair.class);
            StructLayout quadLayout = (StructLayout) FFM.layout(Quad.class);
            UnionLayout unionLayout = (UnionLayout) FFM.layout(IntOrLong.class);
            Arena auto = Arena.ofAuto();

            ECHO_PTR_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "echoPtr",
                            MethodType.methodType(MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(ADDRESS, ADDRESS), auto);
            POPULATE_LIST_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "populateListStub",
                            MethodType.methodType(void.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ADDRESS), auto);
            SUM_PTR_ARRAY_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "sumPtrArrayStub",
                            MethodType.methodType(int.class, MemorySegment.class, int.class)),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), auto);
            SUM_PAIR_BYVAL_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "sumPairByValStub",
                            MethodType.methodType(long.class, MemorySegment.class)),
                    FunctionDescriptor.of(JAVA_LONG, pairLayout), auto);
            MAKE_PAIR_BYVAL_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "makePairByValStub",
                            MethodType.methodType(MemorySegment.class, int.class, long.class)),
                    FunctionDescriptor.of(pairLayout, JAVA_INT, JAVA_LONG), auto);
            SUM_QUAD_BYVAL_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "sumQuadByValStub",
                            MethodType.methodType(long.class, MemorySegment.class)),
                    FunctionDescriptor.of(JAVA_LONG, quadLayout), auto);
            MAKE_QUAD_BYVAL_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "makeQuadByValStub",
                            MethodType.methodType(MemorySegment.class, long.class, long.class, long.class, long.class)),
                    FunctionDescriptor.of(quadLayout, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG), auto);
            FLIP_UNION_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "flipUnionStub",
                            MethodType.methodType(MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(unionLayout, unionLayout), auto);
            OVERLOAD_PAIR_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "getPairFirstOverload",
                            MethodType.methodType(int.class, MemorySegment.class)),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS), auto);
            OVERLOAD_QUAD_FN = linker.upcallStub(
                    l.findStatic(StructDowncallTest.class, "getQuadAOverload",
                            MethodType.methodType(long.class, MemorySegment.class)),
                    FunctionDescriptor.of(JAVA_LONG, ADDRESS), auto);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // ---- Native @Dispatch / @Link declarations ----

    @Dispatch
    private static native Pair echoPair(MemorySegment fn, Pair p);

    @Dispatch
    private static native void populateList(MemorySegment fn, @Out Node[] headOut);

    @Dispatch
    private static native int sumNodePtrs(MemorySegment fn, @In Node[] nodes, int count);

    @Dispatch
    private static native long sumPairByVal(MemorySegment fn, @ByValue Pair p);

    @Dispatch
    private static native @ByValue Pair makePairByVal(MemorySegment fn, int first, long second, Arena arena);

    @Dispatch
    private static native void makePairInto(MemorySegment fn, int first, long second, @Return Pair out);

    @Dispatch
    private static native long sumQuadByVal(MemorySegment fn, @ByValue Quad q);

    @Dispatch
    private static native @ByValue Quad makeQuadByVal(MemorySegment fn, long a, long b, long c, long d, Arena arena);

    @Dispatch
    private static native void makeQuadInto(MemorySegment fn, long a, long b, long c, long d, @Return @ByValue Quad out);

    @Dispatch
    private static native void makeQuadIntoWithErrno(MemorySegment fn, long a, long b, long c, long d,
            @Return Quad out, ErrnoConsumer errno);

    @Dispatch
    private static native @ByValue IntOrLong flipUnion(MemorySegment fn, @ByValue IntOrLong u, Arena arena);

    @Dispatch
    private static native int overloaded(MemorySegment fn, Pair p);

    @Dispatch
    private static native long overloaded(MemorySegment fn, Quad q);

    @Link(name = "memcpy")
    private static native Pair copyPairViaMemcpy(Pair dest, Pair src, long bytes);

    @Test
    public void testStructPointersNullAndHeapSegment() {
        assumeTrue(StructDowncallTest.class.getModule().isNativeAccessEnabled());
        try (Arena arena = Arena.ofConfined()) {
            Pair p = FFM.allocate(arena);
            p.first = 42;
            p.second = 999L;

            Pair echoed = echoPair(ECHO_PTR_FN, p);
            assertFalse(echoed == null);
            assertEquals(42, echoed.first);
            assertEquals(999L, echoed.second);

            // Java null -> C NULL -> MemorySegment.NULL -> ret == null is true
            Pair nullEcho = echoPair(ECHO_PTR_FN, null);
            assertTrue(nullEcho == null);

            // Heap-backed struct copied in/out by SegmentArgumentStep
            MemorySegment heapDst = MemorySegment.ofArray(new long[2]);
            Pair dst = FFM.as(heapDst);
            copyPairViaMemcpy(dst, p, FFM.sizeof(Pair.class));
            assertEquals(42, dst.first);
            assertEquals(999L, dst.second);

            // Native destination returns reinterpreted pointer to destination
            Pair nativeDst = FFM.allocate(arena);
            Pair ret = copyPairViaMemcpy(nativeDst, p, FFM.sizeof(Pair.class));
            assertEquals(42, ret.first);
            assertEquals(999L, ret.second);
        }
    }

    @Test
    public void testOutAndInStructPointerArrays() {
        assumeTrue(StructDowncallTest.class.getModule().isNativeAccessEnabled());
        Node[] out = new Node[1];
        populateList(POPULATE_LIST_FN, out);
        Node curr = out[0];
        assertFalse(curr == null);
        int sum = 0;
        int count = 0;
        while (curr != null) {
            sum += curr.value;
            count++;
            curr = curr.next;
        }
        assertEquals(2, count);
        assertEquals(30, sum);

        try (Arena arena = Arena.ofConfined()) {
            Node a = FFM.allocate(arena);
            a.value = 5;
            Node b = FFM.allocate(arena);
            b.value = 7;
            Node[] arr = new Node[] { a, null, b };
            assertEquals(12, sumNodePtrs(SUM_PTR_ARRAY_FN, arr, arr.length));
        }
    }

    @Test
    public void testByValueAndReturnStructsAndUnions() {
        assumeTrue(StructDowncallTest.class.getModule().isNativeAccessEnabled());
        try (Arena arena = Arena.ofConfined()) {
            Pair p = FFM.allocate(arena);
            p.first = 7;
            p.second = 35L;
            assertEquals(42L, sumPairByVal(SUM_PAIR_BYVAL_FN, p));

            Pair made = makePairByVal(MAKE_PAIR_BYVAL_FN, 12, 345L, arena);
            assertEquals(12, made.first);
            assertEquals(345L, made.second);

            Pair into = FFM.allocate(arena);
            makePairInto(MAKE_PAIR_BYVAL_FN, 88, 999L, into);
            assertEquals(88, into.first);
            assertEquals(999L, into.second);

            // Larger 32-byte struct (sret path)
            Quad q = FFM.allocate(arena);
            q.a = 1L;
            q.b = 2L;
            q.c = 3L;
            q.d = 4L;
            assertEquals(10L, sumQuadByVal(SUM_QUAD_BYVAL_FN, q));

            Quad madeQ = makeQuadByVal(MAKE_QUAD_BYVAL_FN, 10L, 20L, 30L, 40L, arena);
            assertEquals(10L, madeQ.a);
            assertEquals(20L, madeQ.b);
            assertEquals(30L, madeQ.c);
            assertEquals(40L, madeQ.d);

            Quad intoQ = FFM.allocate(arena);
            makeQuadInto(MAKE_QUAD_BYVAL_FN, 100L, 200L, 300L, 400L, intoQ);
            assertEquals(100L, intoQ.a);
            assertEquals(400L, intoQ.d);

            // @Return with heap-backed struct buffer + @Capture ErrnoConsumer
            Quad heapQ = FFM.as(MemorySegment.ofArray(new long[4]));
            Errno[] captured = new Errno[1];
            makeQuadIntoWithErrno(MAKE_QUAD_BYVAL_FN, 5L, 6L, 7L, 8L, heapQ, e -> captured[0] = e);
            assertEquals(5L, heapQ.a);
            assertEquals(6L, heapQ.b);
            assertEquals(7L, heapQ.c);
            assertEquals(8L, heapQ.d);
            assertNotNull(captured[0]);

            // Too-small @Return buffer fails fast
            assertThrows(IllegalArgumentException.class, () -> {
                Quad tinyQ = FFM.as(MemorySegment.ofArray(new long[1]));
                makeQuadInto(MAKE_QUAD_BYVAL_FN, 1L, 2L, 3L, 4L, tinyQ);
            });
            assertThrows(IllegalArgumentException.class,
                    () -> makeQuadInto(MAKE_QUAD_BYVAL_FN, 1L, 2L, 3L, 4L, null));

            // @Union @ByValue param & return
            IntOrLong u = FFM.allocate(arena);
            u.l = 0x100L;
            IntOrLong flipped = flipUnion(FLIP_UNION_FN, u, arena);
            assertEquals(0x1FFL, flipped.l);
            assertEquals(0x1FF, flipped.i);

            // Overloaded @Dispatch / @Link methods taking different struct types
            assertEquals(7, overloaded(OVERLOAD_PAIR_FN, p));
            assertEquals(1L, overloaded(OVERLOAD_QUAD_FN, q));
        }
    }
}
