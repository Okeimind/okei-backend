package io.github.okeimind.api.paging;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Um filtro declarado por uma listagem, dentro de {@link Listing#filters()}. */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({})
public @interface ListingFilter {

  /** Nome do parâmetro de consulta, em snake_case. */
  String name();

  /** Tipo do valor. */
  FilterType type() default FilterType.TEXT;

  /** Tamanho máximo do valor, em caracteres (pontos de código). Acima dele, 422. */
  int maxLength();

  /** Se o parâmetro pode vir mais de uma vez. Sem repetição, o repetido recebe 400. */
  boolean repeatable() default false;
}
