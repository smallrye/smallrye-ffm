package io.smallrye.ffm;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;

/**
 * Intrinsics for allocating, viewing, and inspecting native {@link Struct @Struct}, {@link Union @Union},
 * and native array values.
 * <p>
 * Calls to these methods are rewritten to direct {@link MemorySegment} and {@link SegmentAllocator} operations at build
 * time by {@code smallrye-ffm-maven-plugin}. Invoking them on untransformed classes fails with
 * {@link UnsupportedOperationException}.
 */
public final class FFM {
    private FFM() {
    }

    private static UnsupportedOperationException notTransformed() {
        return new UnsupportedOperationException(
                "Class was not transformed by smallrye-ffm-maven-plugin; FFM intrinsics must be rewritten at build time");
    }

    /**
     * Allocate a single instance of a {@link Struct @Struct} or {@link Union @Union} type using the given allocator.
     * The target type is inferred at build time from the call's use site.
     *
     * @param <T> the inferred structure or union type
     * @param allocator the segment allocator (must not be {@code null})
     * @return the newly allocated structure or union view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static <T> T allocate(SegmentAllocator allocator) {
        throw notTransformed();
    }

    /**
     * Allocate a single instance of a {@link Struct @Struct} or {@link Union @Union} type in an
     * {@linkplain Arena#ofAuto() automatic arena}.
     * The target type is inferred at build time from the call's use site.
     *
     * @param <T> the inferred structure or union type
     * @return the newly allocated structure or union view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static <T> T allocate() {
        throw notTransformed();
    }

    /**
     * Allocate a contiguous native array of {@code count} elements using the given allocator.
     * The array type (either a {@link Struct @Struct}/{@link Union @Union} array or a primitive/{@link MemorySegment}
     * array) is inferred at build time from the call's use site.
     *
     * @param <T> the inferred array type
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static <T> T allocate(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a contiguous native array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     * The array type (either a {@link Struct @Struct}/{@link Union @Union} array or a primitive/{@link MemorySegment}
     * array) is inferred at build time from the call's use site.
     *
     * @param <T> the inferred array type
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static <T> T allocate(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code boolean[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static boolean[] allocateBooleans(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code boolean[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static boolean[] allocateBooleans(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code byte[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static byte[] allocateBytes(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code byte[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static byte[] allocateBytes(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code short[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static short[] allocateShorts(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code short[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static short[] allocateShorts(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code char[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static char[] allocateChars(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code char[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static char[] allocateChars(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code int[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static int[] allocateInts(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code int[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static int[] allocateInts(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code long[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static long[] allocateLongs(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code long[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static long[] allocateLongs(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code float[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static float[] allocateFloats(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code float[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static float[] allocateFloats(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code double[]} array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static double[] allocateDoubles(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code double[]} array of {@code count} elements in an {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static double[] allocateDoubles(long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code MemorySegment[]} pointer array of {@code count} elements using the given allocator.
     *
     * @param allocator the segment allocator (must not be {@code null})
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static MemorySegment[] allocateSegments(SegmentAllocator allocator, long count) {
        throw notTransformed();
    }

    /**
     * Allocate a native {@code MemorySegment[]} pointer array of {@code count} elements in an
     * {@linkplain Arena#ofAuto() automatic arena}.
     *
     * @param count the number of elements to allocate (must be non-negative)
     * @return the newly allocated native array view (not {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static MemorySegment[] allocateSegments(long count) {
        throw notTransformed();
    }

    /**
     * View an existing {@link MemorySegment} as a {@link Struct @Struct}, {@link Union @Union}, or native array type.
     * The target type is inferred at build time from the call's use site.
     *
     * @param <T> the inferred target structure, union, or array type
     * @param segment the backing memory segment (may be {@code null} or {@link MemorySegment#NULL})
     * @return the typed view backed by {@code segment}
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static <T> T as(MemorySegment segment) {
        throw notTransformed();
    }

    /**
     * Obtain the underlying {@link MemorySegment} for a {@link Struct @Struct}, {@link Union @Union},
     * or native array value.
     *
     * @param structOrNativeArray the structure, union, or native array value (may be {@code null})
     * @return the backing memory segment
     * @throws UnsupportedOperationException if the calling class was not transformed at build time
     */
    public static MemorySegment segment(Object structOrNativeArray) {
        throw notTransformed();
    }

    /**
     * {@return the byte size of the given {@link Struct @Struct} or {@link Union @Union} type on the current platform}
     *
     * @param type the structure or union class (must not be {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time or the type is
     *         unsupported on the current platform
     */
    public static long sizeof(Class<?> type) {
        throw notTransformed();
    }

    /**
     * {@return the {@link MemoryLayout} of the given {@link Struct @Struct} or {@link Union @Union} type on the current
     * platform}
     *
     * @param type the structure or union class (must not be {@code null})
     * @throws UnsupportedOperationException if the calling class was not transformed at build time or the type is
     *         unsupported on the current platform
     */
    public static MemoryLayout layout(Class<?> type) {
        throw notTransformed();
    }
}
