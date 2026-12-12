package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.TenantContextException;
import io.github.okeimind.tenancy.TenantContextException.Reason;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Abre o contexto de tenant na conexão da transação corrente, pela função {@code
 * open_tenant_context}. Recusa abrir sem transação ativa ou com a conexão em autocommit, em que o
 * contexto morreria com o próprio comando.
 */
final class TenantContextOpener {

  private static final String OPEN = "SELECT public.open_tenant_context(?, ?, ?, ?)";

  /** SQLSTATE da função quando recusa a combinação. */
  private static final String INVALID_COMBINATION = "TC001";

  private final DataSource dataSource;

  TenantContextOpener(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  void open(TenantScope scope) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new TenantContextException(Reason.NO_TRANSACTION);
    }
    Connection connection = DataSourceUtils.getConnection(dataSource);
    try {
      if (connection.getAutoCommit()) {
        throw new TenantContextException(Reason.NO_TRANSACTION);
      }
      try (PreparedStatement statement = connection.prepareStatement(OPEN)) {
        statement.setString(1, levelName(scope.level()));
        statement.setString(2, scope.environment());
        statement.setObject(3, scope.organizationId(), Types.OTHER);
        statement.setObject(4, scope.accountId(), Types.OTHER);
        statement.execute();
      }
    } catch (SQLException e) {
      if (INVALID_COMBINATION.equals(e.getSQLState())) {
        throw new TenantContextException(Reason.INVALID_SCOPE);
      }
      throw new TenantContextException(Reason.OPEN_FAILED, e);
    } finally {
      DataSourceUtils.releaseConnection(connection, dataSource);
    }
  }

  private static String levelName(TenantScope.Level level) {
    return switch (level) {
      case ORG -> "org";
      case ACCOUNT -> "account";
    };
  }
}
