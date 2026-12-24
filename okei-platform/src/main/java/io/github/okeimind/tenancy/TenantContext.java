package io.github.okeimind.tenancy;

import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;

/**
 * Executa um trabalho com escopo de tenant declarado, dentro de transação. Todo método recebe o
 * escopo: não há abertura sem escopo nem escopo padrão.
 *
 * <p>O escopo vale só durante o trabalho e só na thread que chamou. Ele termina junto com o
 * trabalho, com sucesso ou com exceção, e não passa para outra thread, tarefa assíncrona ou
 * execução seguinte da mesma thread.
 *
 * <p>Quando o trabalho começa uma transação física, o primeiro comando dela é a abertura do
 * contexto no banco. Quando entra numa transação que já existe, a transação precisa ter aberto o
 * mesmo escopo: escopo diferente é recusado com {@link TenantContextException.Reason#SCOPE_CHANGED}
 * e a transação sem contexto com {@link TenantContextException.Reason#NOT_OPENED}; nos dois casos o
 * contexto anterior continua valendo. Uma transação nova ({@code REQUIRES_NEW}) só tem contexto se
 * for aberta por aqui; aberta de outro jeito, ela não herda o contexto da externa.
 *
 * <p>O contexto nunca é aberto em autocommit: uma definição que roda sem transação real, como
 * {@code SUPPORTS} sem transação em curso, {@code NOT_SUPPORTED} ou {@code NEVER}, falha com {@link
 * TenantContextException.Reason#NO_TRANSACTION} antes do trabalho.
 */
public interface TenantContext {

  /** Executa o trabalho com o escopo numa transação {@code REQUIRED}. */
  <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work);

  /** Executa o trabalho com o escopo na transação descrita pela definição. */
  <T extends @Nullable Object> T call(
      TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work);

  /**
   * Escopo em que a chamada corrente roda: o declarado na execução, que precisa ser o mesmo aberto
   * na transação física corrente. É a mesma conferência do interceptor dos repositórios de tenant.
   *
   * @throws TenantContextException sem escopo declarado ({@link
   *     TenantContextException.Reason#NO_SCOPE}), sem transação ativa ({@link
   *     TenantContextException.Reason#NO_TRANSACTION}), com a transação sem contexto ({@link
   *     TenantContextException.Reason#NOT_OPENED}) ou com outro escopo aberto nela ({@link
   *     TenantContextException.Reason#SCOPE_CHANGED})
   */
  TenantScope currentScope();

  /**
   * Troca, dentro da transação física corrente, o escopo aberto por outro escopo {@code org} da
   * mesma organização, roda o trabalho e volta ao escopo anterior. Serve só à ferramenta de
   * operação, que grava o estado da organização e um evento na cadeia de cada ambiente numa
   * transação única; o {@code ArchitectureTest} recusa a chamada fora de {@code ops.cli}. No resto
   * da aplicação, uma transação abre um escopo só.
   *
   * <p>A chamada roda dentro de {@link #call} e exige escopo declarado igual ao aberto na
   * transação. Os dois escopos são {@code org} e da mesma organização; outra combinação é recusada
   * com {@link TenantContextException.Reason#SWITCH_REFUSED} antes de qualquer SQL. A abertura no
   * banco sobrescreve as cinco variáveis e mantém a marca da transação. Antes de deixar cada
   * escopo, a conferência adiada da cabeça da trilha que está pendente roda nele ({@code SET
   * CONSTRAINTS public.audit_event_head_covers IMMEDIATE}): ela lê a cabeça no escopo que gravou o
   * evento, e não no que estiver aberto no {@code COMMIT}. Outra restrição adiada não é antecipada.
   * Se o trabalho falhar, a transação perde a marca de escopo: nenhum repositório de tenant roda
   * mais nela.
   *
   * @throws TenantContextException sem escopo aberto, com escopo declarado diferente do aberto ou
   *     com a combinação recusada
   */
  <T extends @Nullable Object> T switchScope(TenantScope scope, Supplier<T> work);

  /** Executa o trabalho com o escopo numa transação {@code REQUIRED}. */
  default void run(TenantScope scope, Consumer<TransactionStatus> work) {
    call(
        scope,
        status -> {
          work.accept(status);
          return null;
        });
  }

  /** Executa o trabalho com o escopo na transação descrita pela definição. */
  default void run(
      TenantScope scope, TransactionDefinition transaction, Consumer<TransactionStatus> work) {
    call(
        scope,
        transaction,
        status -> {
          work.accept(status);
          return null;
        });
  }
}
