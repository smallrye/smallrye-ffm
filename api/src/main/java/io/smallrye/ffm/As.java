package io.smallrye.ffm;

import static java.lang.annotation.ElementType.*;
import static java.lang.annotation.RetentionPolicy.*;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Link the argument or return type of the method as the given type.
 * <p>
 * When placed on a {@code void}-returning method with a non-{@code void_} {@link AsType},
 * the native function is linked with the specified return type and its return value is discarded.
 */
@Retention(CLASS)
@Target({ METHOD, TYPE_USE })
public @interface As {
    /**
     * {@return the type to link as}
     */
    AsType value();
}
