package archfixtures.tenanttx.tenancy.internal;

import io.github.okeimind.tenancy.TenantScoped;
import org.springframework.transaction.PlatformTransactionManager;

/** Cumpre a regra: o tenancy é o módulo que abre a transação com o contexto. */
public class ScopedTransactions implements TenantScoped {

  private final PlatformTransactionManager transactionManager;

  public ScopedTransactions(PlatformTransactionManager transactionManager) {
    this.transactionManager = transactionManager;
  }
}
