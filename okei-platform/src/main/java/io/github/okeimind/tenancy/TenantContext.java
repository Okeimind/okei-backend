package io.github.okeimind.tenancy;

import java.util.function.Consumer;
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
