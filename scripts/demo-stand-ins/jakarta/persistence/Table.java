package jakarta.persistence;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** A stand-in for the demo repo: just enough for its Order. */
@Retention(RetentionPolicy.RUNTIME)
public @interface Table {
    String name() default "";
}
