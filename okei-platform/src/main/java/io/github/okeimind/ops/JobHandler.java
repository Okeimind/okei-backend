package io.github.okeimind.ops;

/**
 * Tratador de um tipo de job. Cada tratador é um bean do Spring; o laço de execução reivindica só
 * os tipos que têm tratador, e dois tratadores para o mesmo tipo impedem a subida.
 *
 * <p>{@link #handle} roda dentro da transação que já abriu o contexto {@code account} do job. Se
 * ele termina sem exceção, o job é concluído na mesma transação. Se lança, a transação é desfeita e
 * o job é reagendado com backoff até o limite de tentativas. A mensagem da exceção não é guardada:
 * a fila registra só a classe dela.
 */
public interface JobHandler {

  /** Tipo atendido, no formato aceito por {@link JobQueue#enqueue}. */
  String type();

  void handle(Job job) throws Exception;
}
