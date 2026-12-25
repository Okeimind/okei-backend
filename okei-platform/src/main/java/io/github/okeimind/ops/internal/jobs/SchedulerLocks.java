package io.github.okeimind.ops.internal.jobs;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Trava das tarefas recorrentes na tabela {@code shedlock}, que não tem dado de tenant.
 *
 * <p>Pegar, conferir e soltar a trava usam a hora do banco. Com a hora da aplicação, uma trava
 * gravada com o relógio adiantado ficaria presa até aquela data, e todo controle agendado pararia.
 *
 * <p>O ShedLock ainda lê o {@link ClockProvider}, um relógio estático da biblioteca, ao montar a
 * configuração de cada tentativa. {@link #jdbc} o aponta para o {@link Clock} da aplicação, mas
 * esse instante não chega à tabela.
 *
 * <p>Antes de cada tentativa, o prazo gravado além do máximo da tarefa é cortado para esse máximo
 * ({@link LimitedLocks}). Sem isso, um relógio do banco adiantado e depois corrigido pararia a
 * tarefa até a data errada.
 */
public final class SchedulerLocks {

  static final String TABLE = "public.shedlock";

  /** Conta os cortes, com o rótulo {@code task}, o nome da trava. */
  public static final String LIMITED_METRIC = "okei.scheduler.lock.clock.anomaly";

  private static final Logger LOG = LoggerFactory.getLogger(SchedulerLocks.class);

  private SchedulerLocks() {}

  public static LockProvider jdbc(DataSource dataSource, Clock clock, MeterRegistry registry) {
    ClockProvider.setClock(clock);
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    UtcTransactions transactions = new UtcTransactions(dataSource);
    LockProvider locks =
        new JdbcTemplateLockProvider(
            JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(jdbc)
                .withTransactionManager(transactions)
                .withTableName(TABLE)
                .usingDbTime()
                .build());
    return new LimitedLocks(locks, jdbc, transactions, registry);
  }

  /**
   * Corta a trava gravada além do prazo máximo da tarefa e só depois tenta tomá-la. Com o relógio
   * certo, ninguém grava mais que agora mais esse prazo; além dele, o instante veio de um relógio
   * adiantado.
   *
   * <p>O corte vai até agora mais o prazo, e nunca até agora: quem tomou a trava com o relógio
   * adiantado pode ainda estar rodando. A trava vencida fica como está.
   *
   * <p>O agora é o {@code clock_timestamp()}, e não o início da transação. Outra instância pode
   * tomar a trava entre esse início e o corte, e a trava dela, legítima, pareceria passar do prazo
   * por milissegundos.
   */
  static final class LimitedLocks implements LockProvider {

    private static final String LIMIT =
        "UPDATE "
            + TABLE
            + " SET lock_until = pg_catalog.clock_timestamp() + ? * interval '1 millisecond'"
            + " WHERE name = ?"
            + " AND lock_until > pg_catalog.clock_timestamp() + ? * interval '1 millisecond'";

    private final LockProvider locks;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MeterRegistry registry;
    private final Map<String, Counter> limited = new ConcurrentHashMap<>();

    LimitedLocks(
        LockProvider locks,
        JdbcTemplate jdbc,
        PlatformTransactionManager transactions,
        MeterRegistry registry) {
      this.locks = locks;
      this.jdbc = jdbc;
      this.transaction = new TransactionTemplate(transactions);
      this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      this.registry = registry;
    }

    @Override
    public Optional<SimpleLock> lock(LockConfiguration configuration) {
      limit(configuration.getName(), configuration.getLockAtMostFor().toMillis());
      return locks.lock(configuration);
    }

    /** Se o corte falha, a trava ainda é tentada: sem ele, a tarefa roda como antes. */
    private void limit(String task, long term) {
      Counter counter = limited.computeIfAbsent(task, this::counter);
      try {
        Integer rows = transaction.execute(status -> jdbc.update(LIMIT, term, task, term));
        if (rows != null && rows > 0) {
          counter.increment();
          LOG.warn("scheduler lock limited to the longest run of its task: task={}", task);
        }
      } catch (RuntimeException e) {
        // Só a classe: a mensagem pode trazer detalhe do banco
        LOG.error("scheduler lock limit failed: task={} failure={}", task, e.getClass().getName());
      }
    }

    private Counter counter(String task) {
      return Counter.builder(LIMITED_METRIC)
          .description("Travas de tarefa agendada gravadas além do prazo máximo e cortadas")
          .tag("task", task)
          .register(registry);
    }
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
