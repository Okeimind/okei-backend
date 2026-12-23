package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.TenantScope;
import java.util.Optional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Marca da transação física: o escopo que o {@code TenantContext} abriu nela.
 *
 * <p>A marca é um recurso da transação. Quando a transação é suspensa, como numa {@code
 * REQUIRES_NEW}, a marca sai junto e volta na retomada. Assim a transação interna não vê a marca da
 * externa.
 *
 * <p>A marca sai no {@code beforeCompletion}, antes do commit ou do rollback no banco. Depois dele,
 * o contexto do PostgreSQL já acabou, e um gancho que rode depois do commit ({@code afterCommit},
 * {@code afterCompletion} ou um listener de evento transacional) não acha a marca: o repositório de
 * tenant falha em vez de ler sem contexto. O {@code afterCompletion} tira de novo, para o caso de a
 * transação terminar sem passar pelo {@code beforeCompletion}.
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

  /**
   * Troca a marca da transação corrente pelo escopo que acabou de ser aberto na mesma conexão. Só a
   * troca de escopo da ferramenta de operação chama.
   */
  static void replace(TenantScope scope) {
    marker().scope = scope;
    TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
    TransactionSynchronizationManager.bindResource(KEY, scope);
  }

  /**
   * Tira a marca da transação corrente até o fim dela, depois de uma troca de escopo que falhou: o
   * contexto do banco já não é conhecido, e nenhum repositório de tenant roda mais nesta transação.
   */
  static void clear() {
    for (TransactionSynchronization synchronization :
        TransactionSynchronizationManager.getSynchronizations()) {
      if (synchronization instanceof Marker marker) {
        marker.completing = true;
      }
    }
    TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
  }

  private static Marker marker() {
    for (TransactionSynchronization synchronization :
        TransactionSynchronizationManager.getSynchronizations()) {
      if (synchronization instanceof Marker marker && !marker.completing) {
        return marker;
      }
    }
    throw new IllegalStateException("no tenant context marker in the current transaction");
  }

  /**
   * Sincronização da marca. Depois do {@code beforeCompletion}, a transação está terminando, e a
   * marca não volta mais: uma suspensão dentro de um {@code afterCommit}, como uma {@code
   * REQUIRES_NEW}, chama o {@code resume()} no fim e, sem essa guarda, devolveria a marca a uma
   * transação que já fez commit.
   */
  private static final class Marker implements TransactionSynchronization {

    private TenantScope scope;
    private boolean completing;

    Marker(TenantScope scope) {
      this.scope = scope;
    }

    @Override
    public void suspend() {
      TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
    }

    @Override
    public void resume() {
      if (!completing) {
        TransactionSynchronizationManager.bindResource(KEY, scope);
      }
    }

    @Override
    public void beforeCompletion() {
      completing = true;
      TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
    }

    @Override
    public void afterCompletion(int status) {
      completing = true;
      TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
    }
  }
}
