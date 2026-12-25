package io.github.okeimind.ops;

import java.time.Duration;

/**
 * Tratador de um tipo de job que chama serviço externo. Roda em três fases, para a espera pelo
 * serviço não prender transação nem conexão do banco:
 *
 * <ol>
 *   <li>{@link #prepare}, numa transação curta no escopo {@code account} do job, grava o que for
 *       preciso para reconhecer a repetição. O {@code COMMIT} acontece antes da chamada;
 *   <li>{@link #call} faz a chamada, sem transação e sem conexão emprestada do pool;
 *   <li>{@link #apply}, numa transação nova no mesmo escopo, grava o resultado. O job é concluído
 *       com o token de lease na mesma transação, antes de {@code apply} rodar: se o lease foi
 *       perdido, {@code apply} não é chamado e nada é gravado.
 * </ol>
 *
 * <p>O valor que {@code prepare} devolve só existe na memória da execução. Ele não pode ir para o
 * payload, coluna, log, métrica, mensagem de exceção nem campo do tratador, que é um bean só para
 * todas as execuções. Depois de uma queda, a repetição começa de novo em {@code prepare}, com um
 * valor novo.
 *
 * <p>{@code call} devolve o resultado de domínio, inclusive a recusa definitiva do serviço, e
 * {@code apply} o grava. Exceção em qualquer fase é falha técnica: o job é reagendado com backoff
 * até o limite de tentativas, sem passar pelas fases seguintes. {@link
 * PermanentJobFailureException} leva o job a {@code failed} na hora. A fila registra só a classe da
 * exceção.
 *
 * <p>A chamada pode acontecer mais de uma vez para o mesmo job: a queda depois da entrega e antes
 * de {@code apply} repete as três fases. {@link Job#attempt()} deixa o tratador limitar as
 * repetições. O guia é {@code docs/dev/jobs.md}.
 *
 * @param <V> valor que passa de uma fase à outra
 * @param <R> resultado de domínio da chamada
 */
public non-sealed interface PhasedJobHandler<V, R> extends TypedJobHandler {

  /** Fase 1. Roda em transação e não chama serviço externo. */
  EphemeralValue<V> prepare(Job job) throws Exception;

  /** Fase 2. Roda sem transação e não usa o banco. Nunca devolve {@code null}. */
  R call(Job job, EphemeralValue<V> value) throws Exception;

  /** Fase 3. Roda em transação, com o job já concluído nela, e não chama serviço externo. */
  void apply(Job job, EphemeralValue<V> value, R result) throws Exception;

  /**
   * Prazo da transação de {@link #prepare}, de 5 segundos se o tratador não disser outro. A fase é
   * curta: ela gasta o lease antes de a chamada começar.
   */
  default Duration prepareDeadline() {
    return Duration.ofSeconds(5);
  }

  /**
   * Prazo de {@link #call}, somados os prazos do cliente que ela usa. Quem o faz valer é o cliente;
   * aqui ele entra na conta do lease. Com prazo só por leitura, uma resposta lenta passa da soma.
   */
  Duration callDeadline();

  /**
   * Prazo da transação de {@link #apply}. A fila só sobe com {@code okei.jobs.lease} maior que a
   * soma dos três prazos.
   */
  Duration applyDeadline();
}
