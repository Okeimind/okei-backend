package io.github.okeimind.idempotency;

import java.util.Optional;
import java.util.UUID;

/**
 * Lê de novo, na repetição de um pedido, o recurso de um tipo. Roda na transação da requisição, com
 * o escopo de tenant do ator, sob a RLS.
 *
 * <p>Devolve só o que pode ser mostrado de novo: segredo de exibição única (como o segredo de uma
 * credencial ou a URL de assinatura) não volta. Recurso apagado ou fora do escopo do ator devolve
 * vazio, sem distinguir os dois casos.
 */
public interface ReplayReader {

  /** Tipo do recurso, o mesmo de {@link Idempotent#resource()}. */
  String resource();

  /** Corpo da resposta da repetição, ou vazio quando o recurso não está disponível ao ator. */
  Optional<?> read(UUID id);
}
