package archfixtures.idempotentpost.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;

/** Composta de dois níveis: esta, a {@link PostRoute} e o {@code RequestMapping}. */
@PostRoute
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface DeepPost {

  @AliasFor(annotation = PostRoute.class, attribute = "route")
  String[] value() default {};
}
