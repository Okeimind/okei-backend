package io.github.okeimind.shared;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Liga uma rota pública dinâmica à sua classe de limite por endereço. O limite é conferido antes da
 * autenticação própria da rota e antes de o corpo ser lido. Todo método de controller da página de
 * assinatura e do validador declara esta anotação ou {@link PublicRouteLimitExempt}.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface PublicRouteLimit {

  /** A classe da rota. */
  PublicRouteClass value();
}
