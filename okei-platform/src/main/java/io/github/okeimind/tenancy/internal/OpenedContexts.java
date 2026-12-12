package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.TenantScope;
import java.util.Optional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Marca da transação física: o escopo que o {@code TenantContext} abriu nela.
 *
 * <p>A marca é um recurso da transação. Quando a transação é suspensa, como numa {@code
 * REQUIRES_NEW}, a marca sai junto e volta na retomada; no fim da transação, com commit ou
 * rollback, ela é desfeita. Assim a transação interna não vê a marca da externa.
 */
final class OpenedContexts {

  private static final Object KEY =
      new Object() {
        @Override
        public String toString() {
          return "tenant context of the physical transaction";
        }
      };

  private OpenedContexts() {}

  static Optional<TenantScope> current() {
    return Optional.ofNullable((TenantScope) TransactionSynchronizationManager.getResource(KEY));
  }

  /** Marca a transação física corrente com o escopo aberto nela. */
  static void bind(TenantScope scope) {
    TransactionSynchronizationManager.registerSynchronization(new Marker(scope));
    TransactionSynchronizationManager.bindResource(KEY, scope);
  }

  private record Marker(TenantScope scope) implements TransactionSynchronization {

    @Override
    public void suspend() {
      TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
    }

    @Override
    public void resume() {
      TransactionSynchronizationManager.bindResource(KEY, scope);
    }

    @Override
    public void afterCompletion(int status) {
      TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
    }
  }
}
