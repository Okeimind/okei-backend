package io.github.okeimind.shared;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Rota pública sem limite por endereço, como a que só entrega um recurso estático. */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface PublicRouteLimitExempt {

  /** Por que a rota não precisa do limite. */
  String reason();
}
