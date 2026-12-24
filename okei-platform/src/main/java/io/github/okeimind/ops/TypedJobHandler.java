package io.github.okeimind.ops;

/**
 * Tratador de um tipo de job. O modo de execução vem da interface que o tratador implementa: {@link
 * JobHandler} roda numa transação só, e {@link PhasedJobHandler} roda em três fases, com a chamada
 * externa fora de transação.
 *
 * <p>Cada tratador é um bean do Spring; o laço de execução reivindica só os tipos que têm tratador,
 * e dois tratadores para o mesmo tipo impedem a subida.
 */
public sealed interface TypedJobHandler permits JobHandler, PhasedJobHandler {

  /** Tipo atendido, no formato aceito por {@link JobQueue#enqueue}. */
  String type();
}
