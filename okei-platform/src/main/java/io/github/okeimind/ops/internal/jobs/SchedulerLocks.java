package io.github.okeimind.ops.internal.jobs;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.provider.sql.DatabaseProduct;
import net.javacrumbs.shedlock.support.Utils;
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
 * <p>Antes de cada tentativa, o prazo gravado além do teto da tarefa é cortado para esse teto
 * ({@link LimitedLocks}). Sem isso, um relógio do banco adiantado e depois corrigido pararia a
 * tarefa até a data errada. A tarefa que encontra a trava cortada tenta mais uma vez, logo depois
 * do novo prazo.
 */
public final class SchedulerLocks {

  static final String TABLE = "public.shedlock";

  /** Conta os cortes, com o rótulo {@code task}, o nome da trava. */
  public static final String LIMITED_METRIC = "okei.scheduler.lock.clock.anomaly";

  /**
   * O maior prazo de trava que qualquer instância pode gravar em cada tarefa: o teto que a subida
   * cobra da propriedade dela, ou a constante, nas travas fixas no código. O corte usa o teto, e
   * não o prazo configurado, para que duas instâncias com prazos diferentes, como numa implantação
   * gradual, não cortem a trava legítima uma da outra.
   */
  public static final Map<String, Duration> CEILINGS =
      Map.of(
          "audit-anchor", Duration.ofMinutes(15),
          "audit-anchor-conference", Duration.ofHours(2),
          "keystore-rewrite", Duration.ofMinutes(30),
          "destruction-verifier", Duration.ofMinutes(30),
          "main-trigger-guard", Duration.ofMinutes(10));

  /** Tamanho da coluna {@code locked_by}. */
  static final int OWNER_LENGTH = 255;

  /** Folga da tentativa única depois do prazo cortado. */
  static final Duration RETRY_SLACK = Duration.ofMinutes(1);

  private static final Logger LOG = LoggerFactory.getLogger(SchedulerLocks.class);

  /** Agenda a tentativa única de uma tarefa que encontrou a trava cortada. */
  @FunctionalInterface
  public interface Retries {
    void schedule(String task, Duration delay);
  }

  private SchedulerLocks() {}

  public static LockProvider jdbc(
      DataSource dataSource, Clock clock, MeterRegistry registry, Retries retries) {
    ClockProvider.setClock(clock);
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    UtcTransactions transactions = new UtcTransactions(dataSource);
    String hostname = Utils.getHostname();
    // Um provedor por tentativa, porque o ShedLock fixa o dono no provedor. A trava tomada guarda o
    // dela, e solta com o mesmo dono
    LockProvider locks =
        configuration ->
            new JdbcTemplateLockProvider(
                    JdbcTemplateLockProvider.Configuration.builder()
                        .withJdbcTemplate(jdbc)
                        .withTransactionManager(transactions)
                        .withTableName(TABLE)
                        .withDatabaseProduct(DatabaseProduct.POSTGRES_SQL)
                        .withLockedByValue(owner(hostname))
                        .usingDbTime()
                        .build())
                .lock(configuration);
    return new LimitedLocks(locks, jdbc, transactions, registry, retries);
  }

  /**
   * O dono gravado na trava, um por tomada: o nome da máquina e um sufixo aleatório. O ShedLock
   * solta a trava pelo nome da tarefa e pelo dono. Com o nome da máquina só, o padrão dele, a
   * rodada que perdeu a trava antes da hora soltaria, ao terminar, a trava da rodada seguinte, no
   * mesmo processo ou em outro de mesmo nome, e uma terceira entraria.
   */
  static String owner(String hostname) {
    String suffix = "-" + UUID.randomUUID();
    int room = OWNER_LENGTH - suffix.length();
    return hostname.substring(0, Math.min(hostname.length(), room)) + suffix;
  }

  /**
   * O prazo além do qual a trava da tarefa é cortada. No modo local os prazos são livres, e o
   * configurado acima do teto vale no lugar dele. Vale também para a tarefa fora da lista.
   */
  private static Duration limit(LockConfiguration configuration) {
    Duration ceiling = CEILINGS.getOrDefault(configuration.getName(), Duration.ZERO);
    Duration configured = configuration.getLockAtMostFor();
    return ceiling.compareTo(configured) >= 0 ? ceiling : configured;
  }

  /**
   * Corta a trava gravada além do teto da tarefa e só depois tenta tomá-la. Com o relógio certo,
   * ninguém grava mais que agora mais esse teto; além dele, o instante veio de um relógio
   * adiantado.
   *
   * <p>O corte vai até agora mais o teto, e nunca até agora: quem tomou a trava com o relógio
   * adiantado pode ainda estar rodando. A trava vencida fica como está. Quem cortou e não tomou a
   * trava tenta mais uma vez, {@link #RETRY_SLACK} depois do novo prazo: a tentativa seguinte do
   * agendamento de um controle diário só viria no outro dia.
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
    private final Retries retries;
    private final Map<String, Counter> limited = new ConcurrentHashMap<>();

    LimitedLocks(
        LockProvider locks,
        JdbcTemplate jdbc,
        PlatformTransactionManager transactions,
        MeterRegistry registry,
        Retries retries) {
      this.locks = locks;
      this.jdbc = jdbc;
      this.transaction = new TransactionTemplate(transactions);
      this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      this.registry = registry;
      this.retries = retries;
    }

    @Override
    public Optional<SimpleLock> lock(LockConfiguration configuration) {
      String task = configuration.getName();
      Duration limit = limit(configuration);
      boolean cut = cut(task, limit.toMillis());
      Optional<SimpleLock> taken = locks.lock(configuration);
      if (cut && taken.isEmpty()) {
        retries.schedule(task, limit.plus(RETRY_SLACK));
      }
      return taken;
    }

    /** Se o corte falha, a trava ainda é tentada: sem ele, a tarefa roda como antes. */
    private boolean cut(String task, long limit) {
      Counter counter = limited.computeIfAbsent(task, this::counter);
      try {
        Integer rows = transaction.execute(status -> jdbc.update(LIMIT, limit, task, limit));
        if (rows != null && rows > 0) {
          counter.increment();
          LOG.warn("scheduler lock limited to the longest run of its task: task={}", task);
          return true;
        }
      } catch (RuntimeException e) {
        // Só a classe: a mensagem pode trazer detalhe do banco
        LOG.error("scheduler lock limit failed: task={} failure={}", task, e.getClass().getName());
      }
      return false;
    }

    private Counter counter(String task) {
      return Counter.builder(LIMITED_METRIC)
          .description("Travas de tarefa agendada gravadas além do teto da tarefa e cortadas")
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
