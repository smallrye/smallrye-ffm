package io.smallrye.ffm;

import static java.lang.annotation.ElementType.TYPE_USE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Specify the fixed element count of an inline native array dimension within a {@link Struct @Struct} or {@link Union @Union}.
 * <p>
 * For example, {@code @ByValue int @Length(5) [] @Length(2) []} declares a 5-by-2 inline 2D integer array.
 */
@Retention(CLASS)
@Target(TYPE_USE)
public @interface Length {
    /**
     * {@return the number of elements in this array dimension}
     */
    long value();
}
