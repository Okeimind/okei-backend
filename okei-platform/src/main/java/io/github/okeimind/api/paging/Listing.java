package io.github.okeimind.api.paging;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declaração de uma listagem, no parâmetro {@link PageRequest} do método do controller. A listagem
 * aceita {@code limit}, {@code cursor}, os filtros daqui e, quando {@link #acceptsAccountId()}, o
 * {@code account_id} da conta-alvo. Qualquer outro parâmetro de consulta é recusado antes do
 * método.
 *
 * <pre>{@code
 * @GetMapping("/v1/envelopes")
 * Page<EnvelopeView> list(
 *     @Listing(
 *             resource = "envelopes",
 *             acceptsAccountId = true,
 *             filters = @ListingFilter(name = "external_reference", maxLength = 255))
 *         PageRequest page) { ... }
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface Listing {

  /** Recurso listado, em snake_case. Entra na ligação do cursor. */
  String resource();

  /** Direção da ordem. */
  Direction direction() default Direction.NEWEST_FIRST;

  /** Filtros aceitos, além de {@code limit} e {@code cursor}. */
  ListingFilter[] filters() default {};

  /**
   * Se a operação aceita o {@code account_id} de consulta. O valor é lido e conferido pela
   * autenticação (conta-alvo), nunca pela paginação; aqui ele só entra no conjunto de parâmetros
   * comparado com o contrato.
   */
  boolean acceptsAccountId() default false;
}
