package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.jobs.ChallengeHandler.AttemptLimitException;
import io.github.okeimind.ops.jobs.ChallengeHandler.ChallengeClosedException;
import io.github.okeimind.ops.jobs.ChallengeHandler.Outcome;
import io.github.okeimind.ops.jobs.ChallengeHandler.Provider;
import io.github.okeimind.ops.jobs.ChallengeHandler.SimulatedCrash;
import io.github.okeimind.ops.jobs.PhasedJobs.Challenge;
import io.github.okeimind.ops.jobs.PhasedJobs.Enqueued;
import io.github.okeimind.ops.jobs.PhasedJobs.JobRow;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Valor que existe só na memória entre a primeira e a segunda fase. O tratador de teste gera um
 * valor aleatório, grava só o HMAC e entrega o valor ao provedor-espião. Os testes cobrem a
 * execução sem falha, a queda antes da entrega (thread morta e processo morto), a queda depois da
 * entrega, o limite de tentativas e a concorrência. O valor é procurado em todas as linhas do banco
 * e no log em {@code DEBUG}, sem a máscara da aplicação.
 */
@Testcontainers
class JobPhasesMemoryValueIT {

  private static final byte[] HMAC_KEY = new byte[32];

  static {
    new SecureRandom().nextBytes(HMAC_KEY);
  }

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static PhasedJobs jobs;
  private static HikariDataSource pool;

  @BeforeAll
  static void start() throws SQLException {
    jobs = new PhasedJobs(POSTGRES);
    pool = jobs.workerPool(1);
  }

  @AfterAll
  static void stop() {
    if (jobs != null) {
      jobs.close();
    }
  }

  // Execução sem falha

  @Test
  void valueReachesTheProviderAndStaysOutOfTheDatabaseAndTheLog() throws Exception {
    String type = "test.memory-ok";
    Enqueued enqueued = jobs.enqueue(type);
    Spy spy = new Spy();
    List<String> logged;

    try (DebugLogs logs = DebugLogs.start()) {
      assertThat(runner(type, spy).runOnce(type)).isEqualTo(1);
      logged = logs.events();
    }

    assertThat(spy.values).hasSize(1);
    String value = spy.values.getFirst();
    Challenge challenge = jobs.challenge(enqueued.challenge());
    assertThat(challenge.status()).isEqualTo("accepted");
    assertThat(challenge.hmac()).isEqualTo(ChallengeHandler.hmac(HMAC_KEY, value));
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertNowhere(enqueued, value, logged);
  }

  /** A exceção da chamada traz o valor na mensagem; a fila guarda e registra só a classe. */
  @Test
  void valueInTheMessageOfAFailedCallStaysOutOfTheDatabaseAndTheLog() throws Exception {
    String type = "test.memory-failure";
    Enqueued enqueued = jobs.enqueue(type);
    List<String> values = new CopyOnWriteArrayList<>();
    JobRunner runner =
        runner(
            type,
            (job, value) -> {
              values.add(value);
              throw new IOException("could not deliver " + value);
            });
    List<String> logged;

    try (DebugLogs logs = DebugLogs.start()) {
      assertThat(runner.runOnce(type)).isEqualTo(1);
      logged = logs.events();
    }

    assertThat(jobs.job(enqueued.job()).lastError()).isEqualTo(IOException.class.getName());
    assertThat(logged)
        .anyMatch(event ->
            event.contains(enqueued.job().toString()) && event.contains("failed on attempt 1"));
    assertNowhere(enqueued, values.getFirst(), logged);
  }

  /** Um {@link Error} com o valor na mensagem sai do laço sem ele, e o job fica com o lease. */
  @Test
  void valueInTheMessageOfAnErrorStaysOutOfTheDatabaseTheLogAndTheThrownError() throws Exception {
    String type = "test.memory-error";
    Enqueued enqueued = jobs.enqueue(type);
    List<String> values = new CopyOnWriteArrayList<>();
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(type, pool, HMAC_KEY, 5, (job, value) -> Outcome.ACCEPTED) {
              @Override
              public void apply(Job job, EphemeralValue<String> value, Outcome result) {
                values.add(value.get());
                throw new AssertionError("could not record " + value.get());
              }
            });
    List<String> logged;
    Throwable thrown;

    try (DebugLogs logs = DebugLogs.start()) {
      thrown = catchThrowable(() -> runner.runOnce(type));
      logged = logs.events();
    }

    assertThat(thrown).isInstanceOf(Error.class).hasNoCause();
    assertThat(thrown.getMessage()).doesNotContain(values.getFirst());
    assertThat(logged)
        .anyMatch(event ->
            event.contains(enqueued.job().toString()) && event.contains("keeps its lease"));
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("running");
    assertNowhere(enqueued, values.getFirst(), logged);
  }

  // Queda entre a primeira e a segunda fase

  @Test
  void crashBeforeTheDeliveryLeavesTheLeaseAndTheRepetitionGeneratesAnotherValue()
      throws Exception {
    String type = "test.crash-before";
    Enqueued enqueued = jobs.enqueue(type);
    Spy spy = new Spy();
    spy.crashBeforeSendOnAttempt = 1;
    JobRunner runner = runner(type, spy);

    runUntilTheThreadDies(runner, type);

    byte[] lost = assertAbandonedAfterTheFirstPhase(enqueued);
    assertThat(spy.values).isEmpty();
    assertThat(runner.runOnce(type)).as("antes de o lease vencer").isZero();

    jobs.rewind(enqueued.job(), PhasedJobs.LEASE);
    assertThat(runner.runOnce(type)).isEqualTo(1);
    assertRepeatedWithANewValue(enqueued, lost, spy);
  }

  /** A mesma queda com o processo inteiro: nada roda depois dela, nem {@code finally}. */
  @Test
  void processThatDiesBeforeTheDeliveryLeavesTheLeaseAndTheRepetitionGeneratesAnotherValue(
      @TempDir Path directory) throws Exception {
    String type = "test.process-crash";
    Enqueued enqueued = jobs.enqueue(type);

    assertThat(runInAProcessThatDies(type, directory)).isEqualTo(PhasedCrashMain.KILLED);

    byte[] lost = assertAbandonedAfterTheFirstPhase(enqueued);
    Spy spy = new Spy();
    JobRunner runner = runner(type, spy);
    assertThat(runner.runOnce(type)).as("antes de o lease vencer").isZero();
    jobs.rewind(enqueued.job(), PhasedJobs.LEASE);
    assertThat(runner.runOnce(type)).isEqualTo(1);
    assertRepeatedWithANewValue(enqueued, lost, spy);
  }

  /** O desafio fechado enquanto o job esperava a repetição não ganha HMAC novo nem entrega. */
  @Test
  void repetitionDoesNotTouchAChallengeThatIsNoLongerPending() throws Exception {
    String type = "test.closed-challenge";
    Enqueued enqueued = jobs.enqueue(type);
    Spy spy = new Spy();
    spy.crashBeforeSendOnAttempt = 1;
    JobRunner runner = runner(type, spy);
    runUntilTheThreadDies(runner, type);
    byte[] first = assertAbandonedAfterTheFirstPhase(enqueued);
    close(enqueued.challenge());

    jobs.rewind(enqueued.job(), PhasedJobs.LEASE);
    assertThat(runner.runOnce(type)).isEqualTo(1);

    assertThat(jobs.challenge(enqueued.challenge()).hmac()).isEqualTo(first);
    assertThat(spy.values).isEmpty();
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("failed");
    assertThat(jobs.job(enqueued.job()).lastError())
        .isEqualTo(ChallengeClosedException.class.getName());
  }

  // Queda depois da entrega

  @Test
  void crashAfterTheDeliveryDeliversTwoValuesAndOnlyTheLastOneMatches() throws Exception {
    String type = "test.crash-after";
    Enqueued enqueued = jobs.enqueue(type);
    Spy spy = new Spy();
    spy.crashAfterSendOnAttempt = 1;
    JobRunner runner = runner(type, spy);

    runUntilTheThreadDies(runner, type);
    assertAbandonedAfterTheFirstPhase(enqueued);
    assertThat(spy.values).hasSize(1);

    jobs.rewind(enqueued.job(), PhasedJobs.LEASE);
    assertThat(runner.runOnce(type)).isEqualTo(1);

    assertThat(spy.values).hasSize(2).doesNotHaveDuplicates();
    byte[] stored = jobs.challenge(enqueued.challenge()).hmac();
    assertThat(ChallengeHandler.hmac(HMAC_KEY, spy.values.getFirst())).isNotEqualTo(stored);
    assertThat(ChallengeHandler.hmac(HMAC_KEY, spy.values.getLast())).isEqualTo(stored);
    assertThat(jobs.challenge(enqueued.challenge()).recordedBy()).isEqualTo(2);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
  }

  // Limite de tentativas

  @Test
  void attemptAboveTheLimitOfTheHandlerFailsTheJobWithoutACall() throws Exception {
    String type = "test.attempt-limit";
    Enqueued enqueued = jobs.enqueue(type);
    List<Integer> attempts = new CopyOnWriteArrayList<>();
    JobRunner runner =
        PhasedJobs.runner(
            pool,
            new ChallengeHandler(
                type,
                pool,
                HMAC_KEY,
                2,
                (job, value) -> {
                  attempts.add(job.attempt());
                  throw new IOException("unavailable");
                }));

    for (int attempt = 1; attempt <= 3; attempt++) {
      assertThat(runner.runOnce(type)).isEqualTo(1);
      jobs.rewind(enqueued.job(), java.time.Duration.ofHours(1));
    }

    assertThat(attempts).containsExactly(1, 2);
    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("failed");
    assertThat(row.attempts()).isEqualTo(3).isLessThan(PhasedJobs.MAX_ATTEMPTS);
    assertThat(row.lastError()).isEqualTo(AttemptLimitException.class.getName());
    assertThat(runner.runOnce(type)).isZero();
  }

  // Concorrência

  /**
   * Oito execuções do mesmo tratador se encontram depois da primeira fase e antes de ler o valor.
   * Um valor guardado em campo do bean já estaria trocado nesse ponto. O pool de uma conexão mostra
   * também que nenhuma das oito segura conexão enquanto espera.
   */
  @RepeatedTest(3)
  void concurrentExecutionsOfTheSameTypeDoNotSwapValues() throws Exception {
    int executions = 8;
    String type = "test.concurrent";
    List<Enqueued> enqueued = new ArrayList<>();
    for (int index = 0; index < executions; index++) {
      enqueued.add(jobs.enqueue(type));
    }
    CyclicBarrier everyoneAfterTheFirstPhase = new CyclicBarrier(executions);
    Map<UUID, String> delivered = new ConcurrentHashMap<>();
    ChallengeHandler handler =
        new ChallengeHandler(
            type,
            pool,
            HMAC_KEY,
            5,
            new Provider() {
              @Override
              public void beforeSend(Job job)
                  throws InterruptedException,
                      BrokenBarrierException,
                      java.util.concurrent.TimeoutException {
                everyoneAfterTheFirstPhase.await(30, TimeUnit.SECONDS);
              }

              @Override
              public Outcome send(Job job, String value) {
                delivered.put(job.id(), value);
                return Outcome.ACCEPTED;
              }
            });
    JobRunner runner = PhasedJobs.runner(pool, handler);
    ExecutorService executor = Executors.newFixedThreadPool(executions);
    try {
      List<Future<Integer>> work = new ArrayList<>();
      for (int index = 0; index < executions; index++) {
        work.add(executor.submit(() -> runner.runOnce(type)));
      }
      int claimed = 0;
      for (Future<Integer> result : work) {
        claimed += result.get(60, TimeUnit.SECONDS);
      }
      assertThat(claimed).isEqualTo(executions);
    } finally {
      executor.shutdownNow();
    }

    assertThat(delivered.values()).hasSize(executions).doesNotHaveDuplicates();
    for (Enqueued job : enqueued) {
      assertThat(jobs.challenge(job.challenge()).hmac())
          .isEqualTo(ChallengeHandler.hmac(HMAC_KEY, delivered.get(job.job())));
    }
    assertNoFieldHolds(handler, delivered.values());
  }

  // Apoio

  /** Provedor que guarda o que recebeu e derruba a execução no ponto pedido. */
  private static final class Spy implements Provider {
    private final List<String> values = new CopyOnWriteArrayList<>();
    private volatile int crashBeforeSendOnAttempt;
    private volatile int crashAfterSendOnAttempt;

    @Override
    public void beforeSend(Job job) {
      if (job.attempt() == crashBeforeSendOnAttempt) {
        throw new SimulatedCrash();
      }
    }

    @Override
    public Outcome send(Job job, String value) {
      values.add(value);
      if (job.attempt() == crashAfterSendOnAttempt) {
        throw new SimulatedCrash();
      }
      return Outcome.ACCEPTED;
    }
  }

  private static JobRunner runner(String type, Provider provider) {
    return PhasedJobs.runner(pool, new ChallengeHandler(type, pool, HMAC_KEY, 5, provider));
  }

  private static void runUntilTheThreadDies(JobRunner runner, String type)
      throws InterruptedException {
    AtomicReference<Throwable> death = new AtomicReference<>();
    Thread thread = new Thread(() -> runner.runOnce(type), "phased-crash");
    thread.setUncaughtExceptionHandler((dead, error) -> death.set(error));
    thread.start();
    thread.join(TimeUnit.SECONDS.toMillis(60));
    assertThat(thread.isAlive()).isFalse();
    assertThat(death.get())
        .isInstanceOf(Error.class)
        .hasMessageContaining(SimulatedCrash.class.getName());
  }

  private static int runInAProcessThatDies(String type, Path directory) throws Exception {
    Properties input = new Properties();
    input.setProperty("type", type);
    input.setProperty("url", jobs.jdbcUrl());
    input.setProperty("password", jobs.workerPassword());
    input.setProperty("hmac", HexFormat.of().formatHex(HMAC_KEY));
    // O classpath vai por arquivo: um argumento de processo tem limite de tamanho no Linux.
    Path arguments = directory.resolve("java.args");
    Files.writeString(
        arguments,
        "-cp \""
            + System.getProperty("java.class.path").replace("\\", "\\\\")
            + "\"\n"
            + PhasedCrashMain.class.getName()
            + "\n");
    Path output = directory.resolve("child.log");
    Process child =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + arguments)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      try (OutputStream stream = child.getOutputStream()) {
        input.store(stream, null);
      }
      assertThat(child.waitFor(90, TimeUnit.SECONDS)).as("processo filho terminou").isTrue();
      if (child.exitValue() != PhasedCrashMain.KILLED) {
        throw new AssertionError(
            "the child process ended with "
                + child.exitValue()
                + ": "
                + Files.readString(output, StandardCharsets.UTF_8));
      }
      return child.exitValue();
    } finally {
      child.destroyForcibly();
    }
  }

  /** O job ficou com o lease da tentativa 1, sem resultado, e o HMAC da primeira fase ficou. */
  private static byte[] assertAbandonedAfterTheFirstPhase(Enqueued enqueued) throws SQLException {
    JobRow row = jobs.job(enqueued.job());
    assertThat(row.status()).isEqualTo("running");
    assertThat(row.attempts()).isEqualTo(1);
    assertThat(row.leaseUntil()).isAfter(jobs.databaseNow());
    assertThat(row.lastError()).isNull();
    Challenge challenge = jobs.challenge(enqueued.challenge());
    assertThat(challenge.status()).isEqualTo("pending");
    assertThat(challenge.recordedBy()).isZero();
    assertThat(challenge.hmac()).isNotNull();
    return challenge.hmac();
  }

  private static void assertRepeatedWithANewValue(Enqueued enqueued, byte[] lost, Spy spy)
      throws SQLException {
    Challenge challenge = jobs.challenge(enqueued.challenge());
    assertThat(challenge.hmac()).as("HMAC do valor novo").isNotEqualTo(lost);
    assertThat(spy.values).hasSize(1);
    assertThat(ChallengeHandler.hmac(HMAC_KEY, spy.values.getFirst())).isEqualTo(challenge.hmac());
    assertThat(challenge.status()).isEqualTo("accepted");
    assertThat(challenge.recordedBy()).isEqualTo(2);
    assertThat(jobs.job(enqueued.job()).status()).isEqualTo("done");
    assertThat(jobs.job(enqueued.job()).attempts()).isEqualTo(2);
  }

  private static void close(UUID challenge) throws SQLException {
    try (Connection admin = jobs.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE phases_test.challenge SET status = 'expired' WHERE id = ?")) {
      statement.setObject(1, challenge);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  /** O valor não está em nenhuma linha do banco nem em nenhum evento de log, em nenhuma forma. */
  private static void assertNowhere(Enqueued enqueued, String value, List<String> logged)
      throws SQLException {
    String rows = jobs.everyRow();
    // Controles: a varredura do banco lê o job e o HMAC, e a do log lê o SQL do tratador.
    String hmac = HexFormat.of().formatHex(ChallengeHandler.hmac(HMAC_KEY, value));
    assertThat(rows).contains("public.job ").contains(enqueued.job().toString()).contains(hmac);
    assertThat(logged).anyMatch(event -> event.contains("UPDATE phases_test.challenge"));

    byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
    for (String form :
        List.of(
            value,
            HexFormat.of().formatHex(bytes),
            Base64.getEncoder().withoutPadding().encodeToString(bytes),
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))) {
      assertThat(rows.contains(form)).as("valor no banco").isFalse();
      assertThat(logged.stream().anyMatch(event -> event.contains(form)))
          .as("valor no log")
          .isFalse();
    }
  }

  /** Todo campo do tratador é final e nenhum guarda um valor entregue. */
  private static void assertNoFieldHolds(ChallengeHandler handler, Iterable<String> values)
      throws IllegalAccessException {
    for (Field field : ChallengeHandler.class.getDeclaredFields()) {
      if (field.isSynthetic()) {
        continue;
      }
      assertThat(Modifier.isFinal(field.getModifiers())).as(field.getName()).isTrue();
      field.setAccessible(true);
      String content = String.valueOf(field.get(handler));
      for (String value : values) {
        assertThat(content).as(field.getName()).doesNotContain(value);
      }
    }
  }

  /**
   * Todos os eventos de log em {@code DEBUG}, com a mensagem, os argumentos e a exceção, sem passar
   * pelo encoder da aplicação, que mascara e tira mensagens de exceção.
   */
  private static final class DebugLogs implements AutoCloseable {

    private static final List<String> LOGGERS =
        List.of(
            "io.github.okeimind", "org.springframework.jdbc", "org.springframework.transaction");

    private final List<String> events = new CopyOnWriteArrayList<>();
    private final List<Logger> loggers = new ArrayList<>();
    private final List<Level> levels = new ArrayList<>();
    private final Logger root;
    private final AppenderBase<ILoggingEvent> appender =
        new AppenderBase<>() {
          @Override
          protected void append(ILoggingEvent event) {
            StringBuilder text = new StringBuilder(event.getFormattedMessage());
            text.append(' ').append(event.getMDCPropertyMap());
            text.append(' ').append(Arrays.toString(event.getArgumentArray()));
            if (event.getThrowableProxy() != null) {
              text.append(' ').append(ThrowableProxyUtil.asString(event.getThrowableProxy()));
            }
            events.add(text.toString());
          }
        };

    private DebugLogs(LoggerContext context) {
      root = context.getLogger(Logger.ROOT_LOGGER_NAME);
      for (String name : LOGGERS) {
        Logger logger = context.getLogger(name);
        loggers.add(logger);
        levels.add(logger.getLevel());
        logger.setLevel(Level.DEBUG);
      }
      appender.setContext(context);
      appender.start();
      root.addAppender(appender);
    }

    static DebugLogs start() {
      return new DebugLogs((LoggerContext) LoggerFactory.getILoggerFactory());
    }

    List<String> events() {
      return List.copyOf(events);
    }

    @Override
    public void close() {
      root.detachAppender(appender);
      appender.stop();
      for (int index = 0; index < loggers.size(); index++) {
        loggers.get(index).setLevel(levels.get(index));
      }
    }
  }
}
