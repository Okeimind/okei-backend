package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.ops.internal.jobs.JdbcJobQueue;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Fila de jobs sobre o PostgreSQL com as migrações reais: a API enfileira como {@code app_api} e os
 * workers reivindicam e executam como {@code app_worker}, pela aplicação Spring com a configuração
 * automática da fila.
 *
 * <p>A fila decide pelo relógio do banco. Para o tempo passar sem espera, o teste recua o {@code
 * run_at} e o {@code lease_until} da linha ({@link #rewind}); o {@link MutableClock} só dá os
 * instantes que a aplicação registra.
 *
 * <p>Os papéis de runtime não alteram {@code job} direto: o tratador da cerca de tentativa grava
 * numa tabela-marcadora de teste, {@code queue_test.attempt_marker}, com a política padrão de
 * tenant.
 */
@Testcontainers
class JobQueueIT {

  private static final String CLAIM_FUNCTION = "public.claim_jobs(text, integer, interval)";
  private static final Duration LEASE = Duration.ofSeconds(30);
  // Folga entre o instante simulado e o vencimento real: maior que o tempo entre dois passos.
  private static final Duration MARGIN = Duration.ofSeconds(10);
  private static final Duration BACKOFF_BASE = Duration.ofSeconds(10);
  private static final int MAX_ATTEMPTS = 3;

  private static final String COUNTED = "test.counted";
  private static final String ABANDONED = "test.abandoned";
  private static final String FAILING = "test.failing";
  private static final String EXHAUSTED = "test.exhausted";
  private static final String FENCED = "test.fenced";
  private static final String LATE_RESCHEDULE = "test.late-reschedule";
  private static final String LATE_FAIL = "test.late-fail";
  private static final String TOKEN_SCAN = "test.token-scan";

  // Dados gerados a cada execução: duas organizações, uma conta em cada.
  private static final JobTenant TENANT_A =
      new JobTenant(UUID.randomUUID(), UUID.randomUUID(), "production");
  private static final JobTenant TENANT_B =
      new JobTenant(UUID.randomUUID(), UUID.randomUUID(), "sandbox");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-03-02T12:00:00Z"));
  // Relógio das instâncias com tarefa recorrente, separado do relógio do worker.
  private static final MutableClock SCHEDULER_CLOCK =
      new MutableClock(Instant.parse("2026-03-02T08:00:00Z"));
  private static final RecordingHandlers HANDLERS = new RecordingHandlers();

  private static ConfigurableApplicationContext worker;
  private static JobRunner runner;
  private static JobStore workerStore;

  private static HikariDataSource apiDataSource;
  private static TenantContext apiTenants;
  private static JobQueue apiQueue;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    // A chave estrangeira de job exige a organização e a conta antes do primeiro job.
    try (Connection admin = database.admin()) {
      createAttemptMarkerTable(admin);
      for (JobTenant tenant : List.of(TENANT_A, TENANT_B)) {
        TenantFixtures.createOrganization(
            admin, tenant.organizationId(), "organization", CLOCK.instant());
        TenantFixtures.createAccount(
            admin,
            tenant.accountId(),
            tenant.organizationId(),
            tenant.environment(),
            "account",
            CLOCK.instant());
      }
    }
    worker =
        startApplication(
            WorkerApplication.class,
            "--okei.jobs.lease=" + LEASE,
            "--okei.jobs.batch-size=10",
            "--okei.jobs.backoff-base=" + BACKOFF_BASE,
            "--okei.jobs.backoff-max=1h",
            "--okei.jobs.backoff-jitter=0",
            "--okei.jobs.max-attempts=" + MAX_ATTEMPTS);
    runner = worker.getBean(JobRunner.class);
    workerStore = worker.getBean(JobStore.class);

    apiDataSource = pool("app_api", 2);
    apiTenants =
        new JdbcTenantContext(apiDataSource, new DataSourceTransactionManager(apiDataSource));
    apiQueue =
        new JdbcJobQueue(
            new JobStore(apiDataSource), new UuidV7Generator(CLOCK), CLOCK, MAX_ATTEMPTS);
  }

  @AfterAll
  static void stop() {
    if (worker != null) {
      worker.close();
    }
    if (apiDataSource != null) {
      apiDataSource.close();
    }
  }

  // Concorrência

  @Test
  void fourConcurrentWorkersRunEachOfAThousandJobsExactlyOnce() throws Exception {
    Set<UUID> enqueued = new HashSet<>();
    enqueued.addAll(enqueueMany(TENANT_A, COUNTED, 500));
    enqueued.addAll(enqueueMany(TENANT_B, COUNTED, 500));
    assertThat(enqueued).hasSize(1000);

    int workers = 4;
    CountDownLatch go = new CountDownLatch(1);
    Map<Integer, AtomicInteger> claimedByWorker = new ConcurrentHashMap<>();
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      List<Future<?>> loops = new ArrayList<>();
      for (int index = 0; index < workers; index++) {
        int workerIndex = index;
        claimedByWorker.put(workerIndex, new AtomicInteger());
        loops.add(
            pool.submit(() -> {
              go.await();
              long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
              while (HANDLERS.executions(COUNTED) < 1000 && System.nanoTime() < deadline) {
                int claimed = runner.runOnce(COUNTED);
                claimedByWorker.get(workerIndex).addAndGet(claimed);
                if (claimed == 0) {
                  Thread.sleep(5);
                }
              }
              return null;
            }));
      }
      go.countDown();
      for (Future<?> loop : loops) {
        loop.get(90, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    Map<UUID, Integer> runs = HANDLERS.runsPerJob(COUNTED);
    assertThat(runs.keySet()).isEqualTo(enqueued);
    assertThat(runs.values()).containsOnly(1);
    assertThat(claimedByWorker.values()).allSatisfy(count -> assertThat(count.get()).isPositive());
    assertThat(statusCounts(COUNTED)).containsExactly(Map.entry("done", 1000));
    assertThat(HANDLERS.wrongTenant()).isZero();
  }

  // Lease

  @Test
  void jobOfAWorkerThatDiedReturnsToTheQueueAfterTheLease() throws SQLException {
    UUID id = enqueue(TENANT_A, ABANDONED);

    // O worker reivindica e morre sem concluir.
    List<ClaimedJob> abandoned = workerStore.claim(ABANDONED, 10, LEASE);
    assertThat(abandoned).extracting(ClaimedJob::id).containsExactly(id);
    assertThat(abandoned).extracting(ClaimedJob::attempt).containsExactly(1);

    assertThat(runner.runOnce(ABANDONED)).isZero();
    // O relógio da aplicação não decide o lease: adiantá-lo não libera o job.
    CLOCK.advance(LEASE.multipliedBy(2));
    assertThat(runner.runOnce(ABANDONED)).isZero();
    rewind(id, LEASE.minus(MARGIN));
    assertThat(runner.runOnce(ABANDONED)).isZero();

    rewind(id, MARGIN);
    assertThat(runner.runOnce(ABANDONED)).isEqualTo(1);

    assertThat(HANDLERS.attempts(ABANDONED, id)).containsExactly(2);
    JobRow row = row(id);
    assertThat(row.status()).isEqualTo("done");
    assertThat(row.attempts()).isEqualTo(2);
    assertThat(row.leaseUntil()).isNull();
    assertThat(row.finishedAt()).isEqualTo(CLOCK.instant());
    assertThat(runner.runOnce(ABANDONED)).isZero();
  }

  @Test
  void jobWhoseLastAttemptOutlivesTheLeaseEndsAsFailedWithoutRunningAgain() throws SQLException {
    UUID id = enqueue(TENANT_B, EXHAUSTED);

    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      assertThat(workerStore.claim(EXHAUSTED, 10, LEASE))
          .extracting(ClaimedJob::attempt)
          .containsExactly(attempt);
      rewind(id, LEASE);
    }

    assertThat(runner.runOnce(EXHAUSTED)).isEqualTo(1);

    assertThat(HANDLERS.attempts(EXHAUSTED, id)).isEmpty();
    JobRow row = row(id);
    assertThat(row.status()).isEqualTo("failed");
    assertThat(row.attempts()).isEqualTo(MAX_ATTEMPTS + 1);
    assertThat(row.lastError()).isEqualTo("lease expired");
    rewind(id, Duration.ofHours(1));
    assertThat(runner.runOnce(EXHAUSTED)).isZero();
  }

  @Test
  void workerWhoseLeaseExpiredCannotRecordTheResultOfTheNextAttempt() throws Exception {
    // Duas linhas-marcadoras servem de alvo para a escrita de cada tentativa no banco.
    UUID firstMarker = createAttemptMarker(TENANT_A);
    UUID secondMarker = createAttemptMarker(TENANT_A);
    UUID id =
        apiTenants.call(
            scopeOf(TENANT_A),
            status -> {
              return apiQueue.enqueue(
                  TENANT_A,
                  FENCED,
                  JobPayload.of(Map.of("firstMarker", firstMarker, "secondMarker", secondMarker)));
            });
    FencedHandler.reset();
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      // Worker A pega a tentativa 1, escreve no banco e fica preso no tratador.
      Future<Integer> workerA = workers.submit(() -> runner.runOnce(FENCED));
      FencedHandler.await(FencedHandler.firstEntered);

      // O lease de A vence e o worker B pega a tentativa 2, que fica em andamento.
      rewind(id, LEASE);
      Future<Integer> workerB = workers.submit(() -> runner.runOnce(FENCED));
      FencedHandler.await(FencedHandler.secondEntered);

      // A termina atrasado: a conclusão da tentativa 1 é recusada e a transação é desfeita.
      FencedHandler.releaseFirst.countDown();
      assertThat(workerA.get(30, TimeUnit.SECONDS)).isEqualTo(1);
      JobRow whileSecondRuns = row(id);
      assertThat(whileSecondRuns.status()).isEqualTo("running");
      assertThat(whileSecondRuns.attempts()).isEqualTo(2);
      assertThat(writtenOn(firstMarker)).as("escrita da tentativa 1").isNull();

      FencedHandler.releaseSecond.countDown();
      assertThat(workerB.get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      FencedHandler.releaseFirst.countDown();
      FencedHandler.releaseSecond.countDown();
      workers.shutdownNow();
    }

    JobRow row = row(id);
    assertThat(row.status()).isEqualTo("done");
    assertThat(row.attempts()).isEqualTo(2);
    assertThat(writtenOn(firstMarker)).as("escrita da tentativa 1").isNull();
    assertThat(writtenOn(secondMarker)).isEqualTo(FencedHandler.written(2));
    assertThat(FencedHandler.attempts).containsExactly(1, 2);
  }

  /**
   * O tratador de A falha depois que o lease venceu e B já reivindicou a tentativa 2. O
   * reagendamento da tentativa 1 não pode devolver à fila o job que B está rodando.
   */
  @Test
  void workerWhoseLeaseExpiredCannotRescheduleTheNextAttempt() throws Exception {
    UUID id = enqueue(TENANT_A, LATE_RESCHEDULE);

    JobRow row = failLateWhileTheNextAttemptRuns(id, LATE_RESCHEDULE);

    assertThat(row.status()).isEqualTo("running");
    assertThat(row.attempts()).isEqualTo(2);
    assertThat(row.lastError()).isNull();
    assertThat(row.leaseUntil()).isNotNull();
  }

  /**
   * Como o anterior, com a tentativa 1 sendo a última: o registro da falha final da tentativa 1 não
   * pode encerrar o job que B está rodando.
   */
  @Test
  void workerWhoseLeaseExpiredCannotFailTheNextAttempt() throws Exception {
    JdbcJobQueue singleAttempt =
        new JdbcJobQueue(new JobStore(apiDataSource), new UuidV7Generator(CLOCK), CLOCK, 1);
    UUID id =
        apiTenants.call(
            scopeOf(TENANT_B),
            status -> {
              return singleAttempt.enqueue(
                  TENANT_B, LATE_FAIL, JobPayload.of(Map.of("accountId", TENANT_B.accountId())));
            });

    JobRow row = failLateWhileTheNextAttemptRuns(id, LATE_FAIL);

    assertThat(row.status()).isEqualTo("running");
    assertThat(row.attempts()).isEqualTo(2);
    assertThat(row.lastError()).isNull();
    assertThat(row.finishedAt()).isNull();
  }

  /**
   * Worker A pega a tentativa 1 e fica preso no tratador; o lease vence e B reivindica a tentativa
   * 2; A é liberado e o tratador lança exceção. Devolve a linha depois que A registrou a falha.
   */
  private static JobRow failLateWhileTheNextAttemptRuns(UUID id, String type) throws Exception {
    LateFailingHandler.reset();
    ExecutorService workers = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> workerA = workers.submit(() -> runner.runOnce(type));
      FencedHandler.await(LateFailingHandler.entered);

      rewind(id, LEASE);
      assertThat(workerStore.claim(type, 10, LEASE))
          .extracting(ClaimedJob::id, ClaimedJob::attempt)
          .containsExactly(tuple(id, 2));

      LateFailingHandler.release.countDown();
      assertThat(workerA.get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      LateFailingHandler.release.countDown();
      workers.shutdownNow();
    }
    assertThat(LateFailingHandler.attempts).containsExactly(1);
    return row(id);
  }

  // Token de lease fora do log

  /**
   * O tratador falha em todas as tentativas, até o estado final: duas passam pelo reagendamento e a
   * última pela falha definitiva. Durante cada tentativa o administrador do banco lê o token, só
   * para a asserção; nenhum evento de log da fila, nem o {@code last_error}, nem o payload o
   * trazem.
   */
  @Test
  void leaseTokenStaysOutOfTheLogTheLastErrorAndThePayload() throws Exception {
    UUID id = enqueue(TENANT_A, TOKEN_SCAN);
    List<String> tokens = new ArrayList<>();
    List<String> logged;
    ExecutorService workers = Executors.newSingleThreadExecutor();
    try (QueueLogs logs = QueueLogs.start()) {
      for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
        LateFailingHandler.reset();
        Future<Integer> work = workers.submit(() -> runner.runOnce(TOKEN_SCAN));
        FencedHandler.await(LateFailingHandler.entered);
        tokens.add(leaseTokenOf(id));
        LateFailingHandler.release.countDown();
        assertThat(work.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        rewind(id, Duration.ofHours(1));
      }
      logged = logs.events();
    } finally {
      LateFailingHandler.release.countDown();
      workers.shutdownNow();
    }

    assertThat(tokens).doesNotContainNull().doesNotHaveDuplicates().hasSize(MAX_ATTEMPTS);
    JobRow row = row(id);
    assertThat(row.status()).isEqualTo("failed");
    assertThat(leaseTokenOf(id)).isNull();
    // A varredura não é vazia: a fila registrou as três falhas do job.
    assertThat(logged).filteredOn(event -> event.contains(id.toString())).hasSize(MAX_ATTEMPTS);
    for (String token : tokens) {
      assertThat(logged).noneMatch(event -> event.contains(token));
      assertThat(row.lastError()).doesNotContain(token);
      assertThat(payloadOf(id)).doesNotContain(token);
    }
  }

  // Retry

  @Test
  void failedJobIsRescheduledWithGrowingBackoffUntilTheAttemptLimit() throws SQLException {
    UUID id = enqueue(TENANT_B, FAILING);

    Instant before = databaseNow();
    assertThat(runner.runOnce(FAILING)).isEqualTo(1);
    Instant after = databaseNow();
    JobRow first = row(id);
    assertThat(first.status()).isEqualTo("pending");
    assertThat(first.attempts()).isEqualTo(1);
    assertThat(first.runAt()).isBetween(before.plus(BACKOFF_BASE), after.plus(BACKOFF_BASE));
    assertThat(first.lastError()).isEqualTo(IllegalStateException.class.getName());
    assertThat(first.leaseUntil()).isNull();

    assertThat(runner.runOnce(FAILING)).as("antes do backoff").isZero();
    rewind(id, BACKOFF_BASE);
    before = databaseNow();
    assertThat(runner.runOnce(FAILING)).isEqualTo(1);
    after = databaseNow();
    JobRow second = row(id);
    assertThat(second.status()).isEqualTo("pending");
    assertThat(second.attempts()).isEqualTo(2);
    Duration secondWait = BACKOFF_BASE.multipliedBy(2);
    assertThat(second.runAt()).isBetween(before.plus(secondWait), after.plus(secondWait));

    rewind(id, secondWait.minus(MARGIN));
    assertThat(runner.runOnce(FAILING)).as("antes do backoff").isZero();
    rewind(id, MARGIN);
    assertThat(runner.runOnce(FAILING)).isEqualTo(1);

    JobRow last = row(id);
    assertThat(last.status()).isEqualTo("failed");
    assertThat(last.attempts()).isEqualTo(MAX_ATTEMPTS);
    assertThat(last.finishedAt()).isEqualTo(CLOCK.instant());
    assertThat(last.lastError()).isEqualTo(IllegalStateException.class.getName());
    assertThat(HANDLERS.attempts(FAILING, id)).containsExactly(1, 2, 3);

    rewind(id, Duration.ofDays(1));
    assertThat(runner.runOnce(FAILING)).isZero();
    assertThat(HANDLERS.attempts(FAILING, id)).hasSize(MAX_ATTEMPTS);
  }

  // Tarefa recorrente com ShedLock

  /**
   * As duas instâncias disparam a tarefa a cada 100 ms de tempo real, mas a trava do ShedLock lê o
   * {@link #SCHEDULER_CLOCK}, que só anda quando o teste manda. Em cada janela o teste espera as
   * duas instâncias tentarem pelo menos três vezes e confere que só uma execução passou; a latência
   * do banco ou da máquina pode atrasar o teste, mas não muda a contagem.
   *
   * <p>O ShedLock lê o relógio duas vezes por tentativa: ao criar a configuração da trava ({@code
   * lockedAt}, de onde sai o {@code lockAtLeastFor}) e no SQL que pega a trava ({@code now}). Se a
   * janela virasse entre as duas leituras, a tentativa pegaria a trava da janela nova com o {@code
   * lockAtLeastFor} contado da janela velha, e uma segunda execução passaria na mesma janela. Por
   * isso o relógio só avança em {@link #advanceSchedulerClock}, sem tentativa em andamento.
   */
  @Test
  void recurringTaskRunsOncePerWindowWithTwoInstances() throws Exception {
    RecurringProbe.RUNS.clear();
    RecurringProbe.ATTEMPTS.clear();
    // Janela nova, depois de qualquer trava deixada por uma execução anterior (lockAtMostFor 10 s).
    advanceSchedulerClock(Duration.ofMinutes(1));
    Instant start = SCHEDULER_CLOCK.instant();
    int windows = 3;
    ConfigurableApplicationContext first = startRecurringInstance("first");
    ConfigurableApplicationContext second = startRecurringInstance("second");
    try {
      for (int window = 0; window < windows; window++) {
        if (window > 0) {
          advanceSchedulerClock(RecurringProbe.WINDOW);
        }
        int firstAttempts = RecurringProbe.attempts("first");
        int secondAttempts = RecurringProbe.attempts("second");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while ((RecurringProbe.attempts("first") < firstAttempts + 3
                || RecurringProbe.attempts("second") < secondAttempts + 3)
            && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        assertThat(RecurringProbe.attempts("first")).isGreaterThanOrEqualTo(firstAttempts + 3);
        assertThat(RecurringProbe.attempts("second")).isGreaterThanOrEqualTo(secondAttempts + 3);
        assertThat(RecurringProbe.RUNS).as("execuções até a janela %d", window).hasSize(window + 1);
      }
    } finally {
      first.close();
      second.close();
      ClockProvider.setClock(Clock.systemUTC());
    }

    List<Instant> runs = RecurringProbe.RUNS.stream().map(RecurringProbe.Run::at).toList();
    assertThat(runs)
        .containsExactly(
            start,
            start.plus(RecurringProbe.WINDOW),
            start.plus(RecurringProbe.WINDOW.multipliedBy(2)));
    assertThat(RecurringProbe.RUNS)
        .extracting(RecurringProbe.Run::instance)
        .allMatch(instance -> instance.equals("first") || instance.equals("second"));
  }

  /** Avança o relógio das instâncias com a trava de escrita: nenhuma tentativa fica no meio. */
  private static void advanceSchedulerClock(Duration duration) {
    Lock lock = RecurringProbe.CLOCK_GATE.writeLock();
    lock.lock();
    try {
      SCHEDULER_CLOCK.advance(duration);
    } finally {
      lock.unlock();
    }
  }

  // Contexto de tenant e papéis

  @Test
  void enqueueNeedsATransactionAndTheTenantContextOfTheJob() {
    assertThatThrownBy(() -> apiQueue.enqueue(TENANT_A, "test.orphan", JobPayload.empty()))
        .isInstanceOf(IllegalStateException.class);

    assertThatThrownBy(() ->
            apiTenants.run(
                scopeOf(TENANT_A),
                status -> {
                  apiQueue.enqueue(TENANT_B, "test.orphan", JobPayload.empty());
                }))
        .rootCause()
        .hasMessageContaining("violates row-level security policy");
  }

  @Test
  void workerWithoutTenantContextSeesNoJobAndTheApiCannotReadThem() throws SQLException {
    enqueue(TENANT_A, "test.hidden");

    try (Connection connection = database.connectAs("app_worker")) {
      connection.setAutoCommit(false);
      assertThat(count(connection, "SELECT count(*) FROM public.job")).isZero();
      connection.rollback();
    }
    try (Connection connection = database.connectAs("app_api");
        Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> statement.executeQuery("SELECT count(*) FROM public.job"))
          .hasMessageContaining("permission denied");
    }
  }

  @Test
  void jobTableHasForcedRowLevelSecurity() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT c.relname || ' ' || c.relrowsecurity || ' ' || c.relforcerowsecurity"
                      + " FROM pg_catalog.pg_class c WHERE c.oid = 'public.job'::regclass"))
          .containsExactly("job true true");
      assertThat(
              strings(
                  admin,
                  "SELECT policyname FROM pg_catalog.pg_policies"
                      + " WHERE schemaname = 'public' AND tablename = 'job'"))
          .containsExactly("tenant_isolation");
    }
  }

  @Test
  void claimFunctionIsSecurityDefinerOfTheBootstrapRoleWithAFixedSearchPath() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT p.prosecdef || ' ' || r.rolname || ' ' || array_to_string(p.proconfig, ';')"
                      + " FROM pg_catalog.pg_proc p"
                      + " JOIN pg_catalog.pg_roles r ON r.oid = p.proowner"
                      + " WHERE p.oid = '"
                      + CLAIM_FUNCTION
                      + "'::regprocedure"))
          .containsExactly("true app_bootstrap search_path=pg_catalog, pg_temp");
      assertThat(canExecuteClaim(admin, "app_worker")).isTrue();
      assertThat(canExecuteClaim(admin, "app_seal")).isTrue();
      assertThat(canExecuteClaim(admin, "app_api")).isFalse();
      assertThat(canExecuteClaim(admin, "app_validator")).isFalse();
      assertThat(
              strings(
                  admin,
                  "SELECT a.privilege_type FROM pg_catalog.pg_proc p, aclexplode(p.proacl) a"
                      + " WHERE p.oid = '"
                      + CLAIM_FUNCTION
                      + "'::regprocedure AND a.grantee = 0"))
          .isEmpty();
    }
  }

  @Test
  void claimFunctionRefusesAnInvalidRequest() throws SQLException {
    try (Connection connection = database.connectAs("app_worker");
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT * FROM public.claim_jobs('test.invalid', ?, interval '1 minute')")) {
      statement.setInt(1, 0);
      assertThatThrownBy(statement::executeQuery).hasMessageContaining("invalid claim request");
    }
  }

  // Apoio

  private static UUID enqueue(JobTenant tenant, String type) {
    return enqueueMany(tenant, type, 1).getFirst();
  }

  private static List<UUID> enqueueMany(JobTenant tenant, String type, int count) {
    return apiTenants.call(
        scopeOf(tenant),
        status -> {
          List<UUID> ids = new ArrayList<>();
          for (int index = 0; index < count; index++) {
            ids.add(
                apiQueue.enqueue(
                    tenant,
                    type,
                    JobPayload.of(Map.of("accountId", tenant.accountId(), "sequence", index))));
          }
          return ids;
        });
  }

  private static TenantScope scopeOf(JobTenant tenant) {
    return TenantScope.account(tenant.environment(), tenant.organizationId(), tenant.accountId());
  }

  private static ConfigurableApplicationContext startApplication(
      Class<?> application, String... extraArguments) throws SQLException {
    List<String> arguments = new ArrayList<>();
    arguments.add("--spring.autoconfigure.exclude=");
    arguments.add("--spring.flyway.enabled=false");
    arguments.add("--spring.datasource.url=" + POSTGRES.getJdbcUrl());
    arguments.add("--spring.datasource.username=app_worker");
    arguments.add("--spring.datasource.password=" + database.passwordOf("app_worker"));
    arguments.add("--spring.datasource.hikari.maximum-pool-size=8");
    arguments.addAll(List.of(extraArguments));
    return new SpringApplicationBuilder(application)
        .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .run(arguments.toArray(String[]::new));
  }

  private static ConfigurableApplicationContext startRecurringInstance(String name)
      throws SQLException {
    return startApplication(
        RecurringApplication.class, "--okei.jobs.enabled=true", "--test.instance=" + name);
  }

  private static HikariDataSource pool(String role, int size) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername(role);
    config.setPassword(database.passwordOf(role));
    config.setMaximumPoolSize(size);
    return new HikariDataSource(config);
  }

  private record JobRow(
      String status,
      int attempts,
      Instant runAt,
      Instant leaseUntil,
      Instant finishedAt,
      String lastError) {}

  private static JobRow row(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT status, attempts, run_at, lease_until, finished_at, last_error"
                    + " FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new JobRow(
            result.getString(1),
            result.getInt(2),
            instant(result, 3),
            instant(result, 4),
            instant(result, 5),
            result.getString(6));
      }
    }
  }

  /** Simula a passagem do tempo para o banco: recua o {@code run_at} e o {@code lease_until}. */
  private static void rewind(UUID id, Duration elapsed) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE public.job SET run_at = run_at - make_interval(secs => ?),"
                    + " lease_until = lease_until - make_interval(secs => ?) WHERE id = ?")) {
      statement.setDouble(1, elapsed.toMillis() / 1000.0);
      statement.setDouble(2, elapsed.toMillis() / 1000.0);
      statement.setObject(3, id);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  /**
   * Tabela de teste em que o tratador da cerca grava, como {@code app_worker}, na transação do job.
   * Segue a política padrão de tenant; o worker só lê e altera a coluna {@code written}.
   */
  private static void createAttemptMarkerTable(Connection admin) throws SQLException {
    String policy =
        """
        NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
        AND environment = NULLIF(current_setting('app.env', true), '')
        AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
        AND CASE NULLIF(current_setting('app.scope', true), '')
              WHEN 'org'     THEN true
              WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
              ELSE false
            END
        """;
    try (Statement statement = admin.createStatement()) {
      statement.execute("CREATE SCHEMA queue_test");
      statement.execute(
          "CREATE TABLE queue_test.attempt_marker (id uuid PRIMARY KEY, organization_id uuid NOT"
              + " NULL, account_id uuid NOT NULL, environment text NOT NULL, written text)");
      statement.execute("ALTER TABLE queue_test.attempt_marker ENABLE ROW LEVEL SECURITY");
      statement.execute("ALTER TABLE queue_test.attempt_marker FORCE ROW LEVEL SECURITY");
      statement.execute(
          "CREATE POLICY tenant_isolation ON queue_test.attempt_marker USING ("
              + policy
              + ") WITH CHECK ("
              + policy
              + ")");
      statement.execute("GRANT USAGE ON SCHEMA queue_test TO app_worker");
      statement.execute(
          "GRANT SELECT, UPDATE (written) ON queue_test.attempt_marker TO app_worker");
    }
  }

  private static UUID createAttemptMarker(JobTenant tenant) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO queue_test.attempt_marker (id, organization_id, account_id,"
                    + " environment) VALUES (?, ?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, tenant.organizationId());
      statement.setObject(3, tenant.accountId());
      statement.setString(4, tenant.environment());
      statement.executeUpdate();
    }
    return id;
  }

  private static String writtenOn(UUID marker) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT written FROM queue_test.attempt_marker WHERE id = ?")) {
      statement.setObject(1, marker);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  /** Token de lease da linha, lido pelo administrador do banco só para as asserções. */
  private static String leaseTokenOf(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT lease_token::text FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  private static String payloadOf(UUID id) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT payload::text FROM public.job WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  private static Instant databaseNow() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT clock_timestamp()")) {
      result.next();
      return instant(result, 1);
    }
  }

  private static Instant instant(ResultSet result, int column) throws SQLException {
    OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }

  private static Map<String, Integer> statusCounts(String type) throws SQLException {
    Map<String, Integer> counts = new TreeMap<>();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT status, count(*) FROM public.job WHERE type = ? GROUP BY status")) {
      statement.setString(1, type);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          counts.put(result.getString(1), result.getInt(2));
        }
      }
    }
    return counts;
  }

  private static boolean canExecuteClaim(Connection connection, String role) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT has_function_privilege(?, ?, 'EXECUTE')")) {
      statement.setString(1, role);
      statement.setString(2, CLAIM_FUNCTION);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBoolean(1);
      }
    }
  }

  private static long count(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getLong(1);
    }
  }

  private static List<String> strings(Connection connection, String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }

  // Aplicações de teste. Sem @Configuration, para a varredura de componentes dos outros testes
  // não as encontrar; o SpringApplicationBuilder registra os métodos @Bean da classe de origem.

  /** Worker com o relógio do teste e os tratadores que registram cada execução. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return CLOCK;
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    JobHandler countedHandler() {
      return HANDLERS.handler(COUNTED, false);
    }

    @Bean
    JobHandler abandonedHandler() {
      return HANDLERS.handler(ABANDONED, false);
    }

    @Bean
    JobHandler exhaustedHandler() {
      return HANDLERS.handler(EXHAUSTED, false);
    }

    @Bean
    JobHandler failingHandler() {
      return HANDLERS.handler(FAILING, true);
    }

    @Bean
    JobHandler fencedHandler(DataSource dataSource) {
      return new FencedHandler(new JdbcTemplate(dataSource));
    }

    @Bean
    JobHandler lateRescheduleHandler() {
      return new LateFailingHandler(LATE_RESCHEDULE);
    }

    @Bean
    JobHandler lateFailHandler() {
      return new LateFailingHandler(LATE_FAIL);
    }

    @Bean
    JobHandler tokenScanHandler() {
      return new LateFailingHandler(TOKEN_SCAN);
    }
  }

  /**
   * Eventos de log do pacote da fila, com tudo o que um encoder escreveria: mensagem formatada,
   * argumentos, MDC e a exceção anexada com a cadeia de causas.
   */
  static final class QueueLogs implements AutoCloseable {

    private final Logger logger;
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> appender =
        new AppenderBase<>() {
          @Override
          protected void append(ILoggingEvent event) {
            StringBuilder text = new StringBuilder(event.getFormattedMessage());
            text.append(' ').append(event.getMDCPropertyMap());
            if (event.getArgumentArray() != null) {
              text.append(' ').append(Arrays.toString(event.getArgumentArray()));
            }
            if (event.getThrowableProxy() != null) {
              text.append(' ').append(ThrowableProxyUtil.asString(event.getThrowableProxy()));
            }
            events.add(text.toString());
          }
        };

    private QueueLogs(Logger logger) {
      this.logger = logger;
    }

    static QueueLogs start() {
      var context = (LoggerContext) LoggerFactory.getILoggerFactory();
      QueueLogs logs = new QueueLogs(context.getLogger("io.github.okeimind.ops"));
      logs.appender.setContext(context);
      logs.appender.start();
      logs.logger.addAppender(logs.appender);
      return logs;
    }

    List<String> events() {
      return List.copyOf(events);
    }

    @Override
    public void close() {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  /**
   * Tratador dos testes da cerca no reagendamento e na falha final: avisa que entrou, espera o
   * teste liberar e lança exceção.
   */
  static final class LateFailingHandler implements JobHandler {

    static volatile CountDownLatch entered = new CountDownLatch(1);
    static volatile CountDownLatch release = new CountDownLatch(1);
    static final List<Integer> attempts = new CopyOnWriteArrayList<>();

    private final String type;

    LateFailingHandler(String type) {
      this.type = type;
    }

    static void reset() {
      entered = new CountDownLatch(1);
      release = new CountDownLatch(1);
      attempts.clear();
    }

    @Override
    public String type() {
      return type;
    }

    @Override
    public void handle(Job job) throws InterruptedException {
      attempts.add(job.attempt());
      entered.countDown();
      FencedHandler.await(release);
      throw new IllegalStateException("handler failed after its lease expired");
    }
  }

  /**
   * Tratador do teste da cerca de tentativa. Cada tentativa grava no job marcador dela, na
   * transação do job, e espera o teste liberar.
   */
  static final class FencedHandler implements JobHandler {

    static volatile CountDownLatch firstEntered = new CountDownLatch(1);
    static volatile CountDownLatch releaseFirst = new CountDownLatch(1);
    static volatile CountDownLatch secondEntered = new CountDownLatch(1);
    static volatile CountDownLatch releaseSecond = new CountDownLatch(1);
    static final List<Integer> attempts = new CopyOnWriteArrayList<>();

    private final JdbcTemplate jdbc;

    FencedHandler(JdbcTemplate jdbc) {
      this.jdbc = jdbc;
    }

    static void reset() {
      firstEntered = new CountDownLatch(1);
      releaseFirst = new CountDownLatch(1);
      secondEntered = new CountDownLatch(1);
      releaseSecond = new CountDownLatch(1);
      attempts.clear();
    }

    static String written(int attempt) {
      return "written by attempt " + attempt;
    }

    static void await(CountDownLatch latch) throws InterruptedException {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("the fenced handler did not reach the expected point");
      }
    }

    @Override
    public String type() {
      return FENCED;
    }

    @Override
    public void handle(Job job) throws InterruptedException {
      attempts.add(job.attempt());
      boolean first = job.attempt() == 1;
      UUID marker = job.payload().uuid(first ? "firstMarker" : "secondMarker");
      int updated =
          jdbc.update(
              "UPDATE queue_test.attempt_marker SET written = ? WHERE id = ?",
              written(job.attempt()),
              marker);
      if (updated != 1) {
        throw new IllegalStateException("marker not visible in the job context");
      }
      (first ? firstEntered : secondEntered).countDown();
      await(first ? releaseFirst : releaseSecond);
    }
  }

  /** Instância com uma tarefa recorrente travada pelo ShedLock. */
  @EnableAutoConfiguration
  static class RecurringApplication {

    @Bean
    Clock clock() {
      return SCHEDULER_CLOCK;
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    RecurringProbe recurringProbe() {
      return new RecurringProbe();
    }

    @Bean
    RecurringTicker recurringTicker(RecurringProbe probe, Environment environment) {
      return new RecurringTicker(probe, environment.getRequiredProperty("test.instance"));
    }
  }

  /** Dispara a tarefa travada a cada 100 ms e conta as tentativas concluídas da instância. */
  static class RecurringTicker {

    private final RecurringProbe probe;
    private final String instance;

    RecurringTicker(RecurringProbe probe, String instance) {
      this.probe = probe;
      this.instance = instance;
    }

    // Conta a tentativa depois que ela terminou: trava, execução e destrava já aconteceram. A
    // trava de leitura cobre a tentativa inteira, e o relógio não muda no meio dela.
    @Scheduled(fixedRate = 100)
    public void tick() {
      Lock lock = RecurringProbe.CLOCK_GATE.readLock();
      lock.lock();
      try {
        probe.run(instance);
        RecurringProbe.ATTEMPTS
            .computeIfAbsent(instance, name -> new AtomicInteger())
            .incrementAndGet();
      } finally {
        lock.unlock();
      }
    }
  }

  /** Tarefa recorrente: uma execução por janela de um segundo do relógio, no cluster. */
  static class RecurringProbe {

    static final Duration WINDOW = Duration.ofSeconds(1);
    static final Queue<Run> RUNS = new ConcurrentLinkedQueue<>();
    static final Map<String, AtomicInteger> ATTEMPTS = new ConcurrentHashMap<>();
    // Leitura: uma tentativa das instâncias. Escrita: o teste avançando o relógio. Justa, para o
    // teste não esperar atrás de uma fila de tentativas.
    static final ReadWriteLock CLOCK_GATE = new ReentrantReadWriteLock(true);

    record Run(String instance, Instant at) {}

    static int attempts(String instance) {
      AtomicInteger count = ATTEMPTS.get(instance);
      return count == null ? 0 : count.get();
    }

    @SchedulerLock(name = "test-recurring-probe", lockAtLeastFor = "PT1S", lockAtMostFor = "PT10S")
    public void run(String instance) {
      RUNS.add(new Run(instance, SCHEDULER_CLOCK.instant()));
    }
  }

  /** Tratadores de teste: guardam a tentativa de cada execução e conferem o tenant do job. */
  static final class RecordingHandlers {

    private final Map<String, Map<UUID, List<Integer>>> attempts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> executions = new ConcurrentHashMap<>();
    private final AtomicInteger wrongTenant = new AtomicInteger();

    JobHandler handler(String type, boolean failing) {
      return new JobHandler() {
        @Override
        public String type() {
          return type;
        }

        @Override
        public void handle(Job job) throws InterruptedException {
          if (!job.payload().uuid("accountId").equals(job.tenant().accountId())) {
            wrongTenant.incrementAndGet();
          }
          attempts
              .computeIfAbsent(type, key -> new ConcurrentHashMap<>())
              .computeIfAbsent(job.id(), key -> new CopyOnWriteArrayList<>())
              .add(job.attempt());
          executions.computeIfAbsent(type, key -> new AtomicInteger()).incrementAndGet();
          if (failing) {
            throw new IllegalStateException("handler failed on purpose");
          }
          Thread.sleep(1);
        }
      };
    }

    int executions(String type) {
      return executions.computeIfAbsent(type, key -> new AtomicInteger()).get();
    }

    List<Integer> attempts(String type, UUID id) {
      return attempts.getOrDefault(type, Map.of()).getOrDefault(id, List.of());
    }

    Map<UUID, Integer> runsPerJob(String type) {
      Map<UUID, Integer> runs = new ConcurrentHashMap<>();
      attempts.getOrDefault(type, Map.of()).forEach((id, list) -> runs.put(id, list.size()));
      return Collections.unmodifiableMap(runs);
    }

    int wrongTenant() {
      return wrongTenant.get();
    }
  }
}
