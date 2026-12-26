package io.github.okeimind.iam;

import java.time.Instant;
import java.util.Objects;

/**
 * Prazo pedido para uma credencial nova. Não pedir nada e pedir uma credencial sem prazo são
 * pedidos diferentes: o primeiro herda.
 */
public sealed interface RequestedExpiry {

  /** Nada foi pedido: na criação vale o prazo de quem cria e, na rotação, o da antiga. */
  record Inherited() implements RequestedExpiry {}

  /** Uma credencial sem prazo. */
  record Never() implements RequestedExpiry {}

  /** Um instante. */
  record At(Instant instant) implements RequestedExpiry {

    public At {
      Objects.requireNonNull(instant, "instant");
    }
  }
}
