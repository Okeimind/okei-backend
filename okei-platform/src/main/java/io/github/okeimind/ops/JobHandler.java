package io.github.okeimind.ops;

/**
 * Tratador de um tipo de job que roda numa transação só. Serve ao trabalho que fica no banco; o
 * tratador que chama serviço externo implementa {@link PhasedJobHandler}.
 *
 * <p>{@link #handle} roda dentro da transação que o {@code TenantContext} abriu com o escopo {@code
 * account} do job. Se ele termina sem exceção, o job é concluído na mesma transação. Se lança, a
 * transação é desfeita e o job é reagendado com backoff até o limite de tentativas. Se lança {@link
 * PermanentJobFailureException}, o job vai a {@code failed} sem nova tentativa. A mensagem da
 * exceção não é guardada: a fila registra só a classe dela (no caso permanente, a da causa).
 *
 * <p>A entrega é pelo menos uma vez: o mesmo job pode rodar mais de uma vez. Acontece quando o
 * lease vence com o tratador ainda trabalhando e outro worker pega o job, ou quando o worker morre
 * depois do efeito e antes de concluir. O que o tratador grava no banco é desfeito junto com a
 * transação do job, mas o efeito fora dela (mensagem enviada, chamada a outro serviço) não é. Por
 * isso o tratador precisa ser idempotente no que faz fora da transação, por exemplo usando o id do
 * job como chave de idempotência.
 */
public non-sealed interface JobHandler extends TypedJobHandler {

  void handle(Job job) throws Exception;
}
