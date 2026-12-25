package io.github.okeimind.ops.internal.jobs;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/**
 * Trava das tarefas recorrentes na tabela {@code shedlock}, que não tem dado de tenant.
 *
 * <p>Pegar, conferir e soltar a trava usam a hora do banco. Com a hora da aplicação, uma trava
 * gravada com o relógio adiantado ficaria presa até aquela data, e todo controle agendado pararia.
 *
 * <p>O ShedLock ainda lê o {@link ClockProvider}, um relógio estático da biblioteca, ao montar a
 * configuração de cada tentativa. {@link #jdbc} o aponta para o {@link Clock} da aplicação, mas
 * esse instante não chega à tabela.
 */
public final class SchedulerLocks {

  static final String TABLE = "public.shedlock";

  private SchedulerLocks() {}

  public static LockProvider jdbc(DataSource dataSource, Clock clock) {
    ClockProvider.setClock(clock);
    return new JdbcTemplateLockProvider(
        JdbcTemplateLockProvider.Configuration.builder()
            .withJdbcTemplate(new JdbcTemplate(dataSource))
            .withTransactionManager(new UtcTransactions(dataSource))
            .withTableName(TABLE)
            .usingDbTime()
            .build());
  }

  /**
   * Transação da trava com a sessão em UTC. O ShedLock grava {@code timezone('utc',
   * CURRENT_TIMESTAMP)}, um instante sem fuso, em colunas {@code timestamptz}, e o PostgreSQL o lê
   * no fuso da sessão, que o driver copia da JVM. Fora de UTC a trava sairia deslocada pela
   * diferença do fuso.
   */
  private static final class UtcTransactions extends DataSourceTransactionManager {

    UtcTransactions(DataSource dataSource) {
      super(dataSource);
    }

    @Override
    protected void prepareTransactionalConnection(
        Connection connection, TransactionDefinition definition) throws SQLException {
      super.prepareTransactionalConnection(connection, definition);
      try (Statement statement = connection.createStatement()) {
        statement.execute("SET LOCAL TIME ZONE 'UTC'");
      }
    }
  }
}
