package io.github.okeimind.ops;

import java.util.UUID;
import java.util.regex.Pattern;

/** Enfileira jobs. Os outros módulos usam a fila só por esta interface. */
public interface JobQueue {

  /** Formato do tipo de job: minúsculas, dígitos, ponto, hífen e sublinhado, até 63 caracteres. */
  Pattern TYPE_FORMAT = Pattern.compile("[a-z][a-z0-9_.-]{0,62}");

  /**
   * Grava o job para rodar assim que um worker o reivindicar e devolve o id dele.
   *
   * <p>Roda na transação de quem chama, que precisa estar aberta e ter o contexto de tenant que
   * cobre a conta do job: o job é gravado junto com a mudança que o originou, ou não é gravado. Sem
   * transação, a chamada falha; fora do contexto, a política de RLS recusa a gravação.
   */
  UUID enqueue(JobTenant tenant, String type, JobPayload payload);
}
