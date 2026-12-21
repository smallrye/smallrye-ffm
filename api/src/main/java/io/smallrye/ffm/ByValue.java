package io.smallrye.ffm;

import static java.lang.annotation.ElementType.TYPE_USE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Mark a {@link Struct @Struct}, {@link Union @Union}, or array type usage as stored or passed by value
 * rather than as a pointer.
 * <p>
 * When applied to a structure or union member field (for example {@code @ByValue public StructInner inner;}),
 * the member is embedded inline within the enclosing layout.
 * When applied to a parameter or return type of a {@link Link @Link} or {@link Dispatch @Dispatch} method,
 * the structure or union is passed or returned by value.
 * When applied to an array element or dimension inside a structure or union alongside {@link Length @Length},
 * the array elements are stored inline in contiguous native memory.
 */
@Retention(CLASS)
@Target(TYPE_USE)
public @interface ByValue {
}
