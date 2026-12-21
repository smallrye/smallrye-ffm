package io.smallrye.ffm.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import org.junit.jupiter.api.Test;

import io.smallrye.ffm.As;
import io.smallrye.ffm.AsType;
import io.smallrye.ffm.ByValue;
import io.smallrye.ffm.FFM;
import io.smallrye.ffm.LayoutStrategy;
import io.smallrye.ffm.Length;
import io.smallrye.ffm.NativeIntValued;
import io.smallrye.ffm.Struct;
import io.smallrye.ffm.Union;

public final class StructBasicTest {
    public StructBasicTest() {
    }

    public enum Color implements NativeIntValued {
        RED(1),
        GREEN(2),
        BLUE(4);

        private final int val;

        Color(int val) {
            this.val = val;
        }

        @Override
        public int nativeValue() {
            return val;
        }

        @Override
        public boolean isPresent() {
            return true;
        }

        public static Color ofNativeValue(int val) {
            return switch (val) {
                case 1 -> RED;
                case 2 -> GREEN;
                case 4 -> BLUE;
                default -> throw new IllegalArgumentException("Unknown Color: " + val);
            };
        }
    }

    @Struct
    public static class Point {
        public int x;
        public int y;
    }

    @Struct
    public static class Node {
        public int val;
        public Node next;
        public @ByValue int @Length(3) [] @Length(2) [] matrix;
        public Node @Length(2) [] ptrs;
    }

    @Struct
    public static class AllTypes {
        public @As(AsType.u8) int u8Val;
        public @As(AsType.u16) int u16Val;
        public @As(AsType.u32) long u32Val;
        public boolean flag;
        public float f;
        public double d;
        public Color color;
        public String label;
        public MemorySegment raw;
        public @ByValue Point origin;
        public @ByValue Point[] contiguousPoints;
    }

    @Union
    public static class NumberUnion {
        public int i;
        public long l;
        public float f;
    }

    @Union
    public static class DeepUnion {
        public @ByValue Point pt;
        public long raw;
        public @ByValue int @Length(2) [] pair;
    }

    @Struct
    public static class DeepOuter {
        public byte tag;
        public StructBasicTest.@ByValue DeepUnion u;
        public StructBasicTest.@ByValue DeepUnion @Length(2) [] @Length(2) [] grid;
    }

    @Struct(layout = LayoutStrategy.EXTERNAL)
    public static class ExtBox {
        public int a;
        public long b;
        public int missingOnAll;
    }

    @Struct(layout = LayoutStrategy.EXTERNAL)
    public static class HostUnsupported {
        public int x;
    }

    @Test
    public void testScalarsEnumStringByValueAndArrays() {
        try (Arena arena = Arena.ofConfined()) {
            AllTypes s = FFM.allocate(arena);
            s.u8Val = 0xFE;
            s.u16Val = 0xBEEF;
            s.u32Val = 0xFFFF_FFF0L;
            s.flag = true;
            s.f = 1.5f;
            s.d = 3.25;
            s.color = Color.BLUE;
            s.label = "hello-ffm";
            MemorySegment target = arena.allocate(ValueLayout.JAVA_INT);
            target.set(ValueLayout.JAVA_INT, 0, 99);
            s.raw = target;

            assertEquals(0xFE, s.u8Val);
            assertEquals(0xBEEF, s.u16Val);
            assertEquals(0xFFFF_FFF0L, s.u32Val);
            assertTrue(s.flag);
            assertEquals(1.5f, s.f);
            assertEquals(3.25, s.d);
            assertEquals(Color.BLUE, s.color);
            assertEquals("hello-ffm", s.label);
            assertEquals(99, s.raw.reinterpret(4).get(ValueLayout.JAVA_INT, 0));

            s.label = null;
            assertNull(s.label);

            // Nested @ByValue struct: mutate in place and copy-assign
            s.origin.x = 10;
            s.origin.y = 20;
            assertEquals(10, s.origin.x);
            assertEquals(20, s.origin.y);

            Point pt2 = FFM.allocate(arena);
            pt2.x = 77;
            pt2.y = 88;
            s.origin = pt2;
            assertEquals(77, s.origin.x);
            assertEquals(88, s.origin.y);

            // @ByValue Point[] contiguous buffer pointer
            Point[] pts = FFM.allocate(arena, 3);
            pts[0].x = 1;
            pts[1].x = 2;
            pts[2].x = 3;
            s.contiguousPoints = pts;
            assertEquals(1, s.contiguousPoints[0].x);
            assertEquals(2, s.contiguousPoints[1].x);
            assertEquals(3, s.contiguousPoints[2].x);

            // FFM.as, FFM.segment, FFM.sizeof, FFM.layout
            MemorySegment backing = FFM.segment(s);
            AllTypes alias = FFM.as(backing);
            assertEquals(77, alias.origin.x);
            assertEquals(FFM.layout(Point.class).byteSize(), FFM.sizeof(Point.class));
            assertEquals(8L, FFM.sizeof(Point.class));
        }
    }

    @Test
    public void testPointersNullLoopsMultiDimAndHeapArray() {
        try (Arena arena = Arena.ofConfined()) {
            Node n1 = FFM.allocate(arena);
            Node n2 = FFM.allocate(arena);
            n1.val = 10;
            n2.val = 20;
            n1.next = n2;
            n2.next = null;

            // Null & equality comparisons on STRUCT provenance
            assertFalse(n1 == null);
            assertTrue(n1 != null);
            assertTrue(n1.next == n2);
            assertFalse(n1 == n2);
            assertTrue(n2.next == null);

            int sum = 0;
            Node cur = n1;
            while (cur != null) {
                sum += cur.val;
                cur = cur.next;
            }
            assertEquals(30, sum);

            // 2D inline @Length array
            assertEquals(3, n1.matrix.length);
            assertEquals(2, n1.matrix[0].length);
            for (int r = 0; r < n1.matrix.length; r++) {
                for (int c = 0; c < n1.matrix[r].length; c++) {
                    n1.matrix[r][c] = r * 10 + c;
                }
            }
            assertEquals(21, n1.matrix[2][1]);

            // Inline pointer array
            assertEquals(2, n1.ptrs.length);
            n1.ptrs[0] = n2;
            n1.ptrs[1] = null;
            assertEquals(20, n1.ptrs[0].val);
            assertTrue(n1.ptrs[1] == null);

            // HEAP_ARRAY of structs (e.g. for @Out params)
            Node[] heapArr = new Node[2];
            heapArr[0] = n1;
            heapArr[1] = null;
            assertEquals(10, heapArr[0].val);
            assertTrue(heapArr[1] == null);

            // Native primitive & segment arrays via FFM.allocate(arena, count) and FFM.allocateInts
            int[] nativeInts = FFM.allocate(arena, 4);
            nativeInts[0] = 11;
            nativeInts[3] = 44;
            assertEquals(11, nativeInts[0]);
            assertEquals(44, nativeInts[3]);

            int[] ints2 = FFM.allocateInts(2);
            ints2[0] = 5;
            ints2[1] = 6;
            assertEquals(11, ints2[0] + ints2[1]);

            MemorySegment[] segs = FFM.allocate(arena, 2);
            segs[0] = MemorySegment.ofAddress(0x1234L);
            assertEquals(0x1234L, segs[0].address());
        }
    }

    @Test
    public void testUnionAndAutoAllocate() {
        NumberUnion u = FFM.allocate();
        assertEquals(8L, FFM.sizeof(NumberUnion.class));
        u.l = 0x1122_3344_5566_7788L;
        assertEquals(0x1122_3344_5566_7788L, u.l);
        u.i = 0x7654_3210;
        assertEquals(0x7654_3210, u.i);
        u.f = 2.5f;
        assertEquals(2.5f, u.f);
    }

    @Test
    public void testExternalLayoutsAndRuntimeUnsupported() {
        try (Arena arena = Arena.ofConfined()) {
            MemoryLayout extLayout = FFM.layout(ExtBox.class);
            assertNotNull(extLayout);
            assertEquals(24L, FFM.sizeof(ExtBox.class));

            ExtBox box = FFM.allocate(arena);
            box.a = 123;
            box.b = 456789L;
            assertEquals(123, box.a);
            assertEquals(456789L, box.b);

            MemorySegment raw = FFM.segment(box);
            assertEquals(123, raw.get(ValueLayout.JAVA_INT, 0L));
            assertEquals(456789L, raw.get(ValueLayout.JAVA_LONG, 16L));

            assertThrows(UnsupportedOperationException.class, () -> {
                ExtBox view = FFM.as(raw);
                int ignored = view.missingOnAll;
            });
            assertThrows(UnsupportedOperationException.class, () -> {
                HostUnsupported unsupported = FFM.allocate(arena);
            });
        }
    }

    @Test
    public void testDeepMixedStructAndUnionNesting() {
        try (Arena arena = Arena.ofConfined()) {
            // DeepUnion: max(Point=8, long=8, int[2]=8) -> size 8, align 8
            assertEquals(8L, FFM.sizeof(DeepUnion.class));
            // DeepOuter: tag(0..1), pad(7), u(8..16), grid(2*2*8=32 -> 16..48) -> size 48
            assertEquals(48L, FFM.sizeof(DeepOuter.class));

            DeepOuter outer = FFM.allocate(arena);
            outer.tag = 7;
            outer.u.pt.x = 111;
            outer.u.pt.y = 222;
            assertEquals(111, outer.u.pair[0]);
            assertEquals(222, outer.u.pair[1]);

            outer.grid[1][0].pt.x = 333;
            outer.grid[1][0].pt.y = 444;
            assertEquals(333, outer.grid[1][0].pair[0]);
            assertEquals(444, outer.grid[1][0].pair[1]);

            // Qualified nested type in FFM.allocate
            StructBasicTest.DeepUnion[] uArr = FFM.allocate(arena, 2);
            uArr[1].pt.x = 55;
            uArr[1].pt.y = 66;
            outer.grid[0][1] = uArr[1];
            assertEquals(55, outer.grid[0][1].pt.x);
            assertEquals(66, outer.grid[0][1].pt.y);
            assertEquals(7, outer.tag);
        }
    }
}
