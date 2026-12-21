package io.smallrye.ffm;

import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Mark a class as a mapping for a native C {@code union} type.
 * <p>
 * Instances of a {@code @Union}-annotated class may not be constructed directly with {@code new};
 * they must be allocated or wrapped via {@link FFM} or returned from a linked native function.
 * All union operations are rewritten to direct {@link java.lang.foreign.MemorySegment} accesses at build time.
 */
@Retention(CLASS)
@Target(TYPE)
public @interface Union {
    /**
     * {@return the strategy used to compute the memory layout of this union}
     */
    LayoutStrategy layout() default LayoutStrategy.NATURAL;
}
