package io.smallrye.ffm;

/**
 * The strategy used to determine the native memory layout of a {@link Struct @Struct} or {@link Union @Union}.
 */
public enum LayoutStrategy {
    /**
     * Compute the native layout automatically using natural C alignment and declaration field order.
     */
    NATURAL,
    /**
     * Resolve the native layout and member offsets from an external platform layout configuration.
     */
    EXTERNAL,
    ;
}
