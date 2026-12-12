package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantContextException;
import io.github.okeimind.tenancy.TenantContextException.Reason;
import io.github.okeimind.tenancy.TenantScope;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link TenantContext} sobre o {@code DataSource} da aplicação e o gerenciador de transação dele.
 *
 * <p>Declara o escopo na execução ({@link DeclaredScope}) e roda o trabalho num {@link
 * TransactionTemplate}. Numa transação física nova, o primeiro comando é a abertura do contexto, e
 * a transação recebe a marca do escopo ({@link OpenedContexts}). Ao entrar numa transação que já
 * existe, confere a marca antes de qualquer coisa, sem desfazer nem marcar a transação externa. Uma
 * transação participante sem marca nunca abre contexto, nem quando o Spring já não a vê como ativa,
 * como depois de uma {@code REQUIRES_NEW} dentro de um {@code afterCompletion}.
 */
public final class JdbcTenantContext implements TenantContext {

  private static final TransactionDefinition REQUIRED = new DefaultTransactionDefinition();

  /** Propagações que entram na transação física em curso, quando há uma. */
  private static final Set<Integer> JOINING =
      Set.of(
          TransactionDefinition.PROPAGATION_REQUIRED,
          TransactionDefinition.PROPAGATION_SUPPORTS,
          TransactionDefinition.PROPAGATION_MANDATORY,
          TransactionDefinition.PROPAGATION_NESTED);

  private final PlatformTransactionManager transactions;
  private final TenantContextOpener opener;

  public JdbcTenantContext(DataSource dataSource, PlatformTransactionManager transactions) {
    this.transactions = Objects.requireNonNull(transactions, "transactions");
    this.opener = new TenantContextOpener(Objects.requireNonNull(dataSource, "dataSource"));
  }

  @Override
  public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
    return call(scope, REQUIRED, work);
  }

  @Override
  public <T extends @Nullable Object> T call(
      TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
    if (scope == null) {
      throw new TenantContextException(Reason.NO_SCOPE);
    }
    Objects.requireNonNull(transaction, "transaction");
    Objects.requireNonNull(work, "work");
    if (joinsCurrentTransaction(transaction)) {
      TenantScope opened =
          OpenedContexts.current().orElseThrow(() -> new TenantContextException(Reason.NOT_OPENED));
      if (!opened.equals(scope)) {
        throw new TenantContextException(Reason.SCOPE_CHANGED);
      }
    }
    TransactionTemplate template = new TransactionTemplate(transactions, transaction);
    return DeclaredScope.call(
        scope,
        () ->
            template.execute(status -> {
              if (OpenedContexts.current().isEmpty()) {
                // Só uma transação física nova abre o contexto. A participante sem marca é a de
                // quem começou sem contexto ou a que já terminou e segue ligada até o cleanup,
                // como num afterCompletion depois de uma REQUIRES_NEW.
                if (status.hasTransaction() && !status.isNewTransaction()) {
                  throw new TenantContextException(Reason.NOT_OPENED);
                }
                opener.open(scope);
                OpenedContexts.bind(scope);
              }
              return work.doInTransaction(status);
            }));
  }

  private static boolean joinsCurrentTransaction(TransactionDefinition transaction) {
    return TransactionSynchronizationManager.isActualTransactionActive()
        && JOINING.contains(transaction.getPropagationBehavior());
  }
}
