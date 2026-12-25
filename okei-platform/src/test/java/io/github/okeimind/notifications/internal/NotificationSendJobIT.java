package io.github.okeimind.notifications.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.EnvelopeFixtures;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.notifications.Accepted;
import io.github.okeimind.notifications.Destination;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.NotificationType;
import io.github.okeimind.notifications.NotificationUnavailableException;
import io.github.okeimind.notifications.PreparedNotification;
import io.github.okeimind.notifications.RecordedNotification;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer.Recipient;
import io.github.okeimind.notifications.adapters.sink.Sinks;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.ops.internal.jobs.Backoff;
import io.github.okeimind.ops.internal.jobs.JdbcJobQueue;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.ops.jobs.DebugLogs;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O envio no {@link JobRunner} real, com as migrações, um pool de uma conexão do {@code app_worker}
 * e uma fonte de conteúdo que sorteia o código na primeira fase.
 */
@Testcontainers
class NotificationSendJobIT {

  private static final Instant NOW = Instant.parse("2026-03-02T12:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
  private static final Duration LEASE = Duration.ofMinutes(5);
  private static final Tenant TENANT =
      new Tenant(UUID.randomUUID(), UUID.randomUUID(), "production");
  private static final JobTenant JOB_TENANT =
      new JobTenant(TENANT.organizationId(), TENANT.accountId(), TENANT.environment());

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static HikariDataSource worker;
  private static HikariDataSource api;
  private static UUID signer;

  private final Source source = new Source();

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, TENANT.organizationId(), "organization", NOW);
      TenantFixtures.createAccount(
          admin, TENANT.accountId(), TENANT.organizationId(), TENANT.environment(), "account", NOW);
      signer = EnvelopeFixtures.signerRow(admin, TENANT, NOW);
    }
    worker = pool("app_worker");
    api = pool("app_api");
  }

  @AfterAll
  static void stop() {
    if (worker != null) {
      worker.close();
    }
    if (api != null) {
      api.close();
    }
  }

  @BeforeEach
  void clean() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("DELETE FROM public.notification");
      statement.execute("DELETE FROM public.job");
    }
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void theAcceptedMessageIsRecordedAndTheCodeStaysInMemory(NotificationChannel channel)
      throws Exception {
    UUID job = enqueue();
    source.channel = channel;
    List<String> duringTheCall = new ArrayList<>();
    List<String> logged;
    String received;

    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED);
        DebugLogs logs = DebugLogs.startWithTheLevelsOfTheApplication()) {
      NotificationPort real = Sinks.local(channel, server.port());
      run(
          port(
              channel,
              request -> {
                duringTheCall.add(
                    text(
                        "SELECT count(*) FILTER (WHERE xact_start IS NOT NULL) || ' of '"
                            + " || (count(*) > 0) FROM pg_catalog.pg_stat_activity"
                            + " WHERE usename = 'app_worker'"));
                try (Connection free = worker.getConnection()) {
                  duringTheCall.add("connection free: " + free.isValid(1));
                }
                return real.send(request);
              }));
      logged = logs.events();
      received = server.received();
    }

    assertThat(duringTheCall).containsExactly("0 of true", "connection free: true");
    assertThat(received).contains(source.code);
    assertThat(text("SELECT status FROM public.job WHERE id = '" + job + "'")).isEqualTo("done");
    assertThat(
            text(
                "SELECT concat_ws(' ', signer_id, environment, channel, type, masked_destination,"
                    + " status, provider, provider_message_id IS NOT NULL, purged_at IS NULL)"
                    + " FROM public.notification"))
        .isEqualTo(
            "%s production %s otp %s sent local_sink t t"
                .formatted(signer, channel.value(), source.destination.masked()));
    assertThat(source.recorded).hasSize(1);
    assertNowhere(logged);
  }

  /**
   * Controle da varredura: sem os níveis do {@code application.yml}, o cliente SMTP escreve o
   * endereço e o código, e o driver do banco, o destino mascarado. A captura vê os dois.
   */
  @Test
  void theCaptureSeesTheSmtpClientAndTheDatabaseDriver() throws Exception {
    enqueue();
    List<String> logged;

    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED);
        DebugLogs logs = DebugLogs.startWithTheLevelsOfTheApplication()) {
      logs.lower("org.eclipse.angus.mail");
      logs.lower("org.postgresql");
      run(Sinks.local(NotificationChannel.EMAIL, server.port()));
      logged = logs.events();
    }

    assertThat(notifications()).isEqualTo(1);
    assertThat(logged).anyMatch(event -> event.contains(source.destination.reveal()));
    assertThat(String.join("", logged)).contains(source.code);
    assertThat(logged).anyMatch(event -> event.contains(source.destination.masked()));
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void theRefusedDestinationEndsTheJobWithAFailedNotification(NotificationChannel channel)
      throws Exception {
    UUID job = enqueue();
    source.channel = channel;

    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.REFUSED);
        DebugLogs logs = DebugLogs.startWithTheLevelsOfTheApplication()) {
      run(Sinks.local(channel, server.port()));
      assertNowhere(logs.events());
    }

    assertThat(jobRow(job)).isEqualTo("done 1 -");
    assertThat(
            text(
                "SELECT status || ' ' || coalesce(provider_message_id, '-')"
                    + " FROM public.notification"))
        .isEqualTo("failed -");
  }

  /** Servidor fora do ar: nada é gravado e a repetição leva outro código. */
  @Test
  void theUnavailableSinkRepeatsTheJobWithoutRecordingAnything() throws Exception {
    UUID job = enqueue();
    int closed = FakeSmtpServer.closedPort();

    try (DebugLogs logs = DebugLogs.startWithTheLevelsOfTheApplication()) {
      run(Sinks.local(NotificationChannel.EMAIL, closed));
      assertNowhere(logs.events());
    }

    assertThat(jobRow(job))
        .isEqualTo("pending 1 " + NotificationUnavailableException.class.getName());
    assertThat(notifications()).isZero();
    assertThat(text("SELECT (run_at > now())::text FROM public.job")).isEqualTo("true");
  }

  /** Outro worker pegou o job durante a chamada: o resultado desta tentativa é descartado. */
  @Test
  void theResultIsDiscardedWithoutTheLease() throws Exception {
    UUID job = enqueue();

    run(
        port(
            NotificationChannel.EMAIL,
            request -> {
              execute("UPDATE public.job SET lease_until = lease_until - interval '1 hour'");
              assertThat(new JobStore(worker).claim(OtpSendHandler.TYPE, 1, LEASE)).hasSize(1);
              return new Accepted("message-" + UUID.randomUUID());
            }));

    assertThat(jobRow(job)).isEqualTo("running 2 -");
    assertThat(notifications()).isZero();
    assertThat(source.recorded).isEmpty();
  }

  /** A mensagem já saiu: o job termina em failed, sem outro envio, e o identificador não vaza. */
  @Test
  void theRepeatedProviderIdFailsTheJobWithoutSendingAgain() throws Exception {
    String repeated = "sentinel-" + UUID.randomUUID();
    List<NotificationRequest> sent = new ArrayList<>();
    NotificationPort port =
        port(
            NotificationChannel.EMAIL,
            request -> {
              sent.add(request);
              return new Accepted(repeated);
            });
    enqueue();
    run(port);
    UUID second = enqueue();
    List<String> logged;

    try (DebugLogs logs = DebugLogs.startWithTheLevelsOfTheApplication()) {
      run(port);
      run(port);
      logged = logs.events();
    }

    assertThat(sent).hasSize(2);
    assertThat(notifications()).isEqualTo(1);
    assertThat(jobRow(second))
        .isEqualTo("failed 1 " + NotificationRepository.DuplicateMessageException.class.getName());
    assertThat(logged).noneMatch(event -> event.contains(repeated));
  }

  /** O que a fonte grava e a notificação valem juntos ou nenhum dos dois vale. */
  @Test
  void theFailureOfTheSourceUndoesTheNotification() throws Exception {
    UUID job = enqueue();
    source.failure = new IllegalStateException("sentinel");

    run(port(NotificationChannel.EMAIL, request -> new Accepted("message-" + UUID.randomUUID())));

    assertThat(notifications()).isZero();
    assertThat(jobRow(job)).isEqualTo("pending 1 " + IllegalStateException.class.getName());
  }

  /** Só o identificador repetido é definitivo; outra recusa do banco guarda a própria causa. */
  @Test
  void anotherRefusalOfTheDatabaseIsNotARepeatedMessage() throws Exception {
    UUID job = enqueue();
    source.recipient = UUID.randomUUID();

    run(port(NotificationChannel.EMAIL, request -> new Accepted("message-" + UUID.randomUUID())));

    assertThat(notifications()).isZero();
    assertThat(jobRow(job))
        .isEqualTo("pending 1 " + DataIntegrityViolationException.class.getName());
  }

  @Test
  void theLongestMaskedDestinationFitsInTheColumn() throws Exception {
    String label = "t".repeat(63);
    enqueue();
    source.fixed = Destination.email("a".repeat(320 - "@b.".length() - 63) + "@b." + label);

    run(port(NotificationChannel.EMAIL, request -> new Accepted("message-" + UUID.randomUUID())));

    assertThat(text("SELECT masked_destination FROM public.notification"))
        .isEqualTo("a***@***." + label);
  }

  private void assertNowhere(List<String> logged) throws SQLException {
    String destination = source.destination.reveal();
    String rows = everyRow();
    assertThat(rows).as("controle: a varredura lê a fila").contains(OtpSendHandler.TYPE);
    assertThat(logged)
        .as("controle: a captura está em TRACE")
        .anyMatch(event -> event.contains("Executing prepared SQL"));
    for (String secret : List.of(destination, source.code)) {
      assertThat(rows).doesNotContain(secret);
      assertThat(logged).noneMatch(event -> event.contains(secret));
    }
    assertThat(logged).noneMatch(event -> event.contains(source.destination.masked()));
  }

  private void run(NotificationPort port) {
    NotificationChannel other =
        port.channel() == NotificationChannel.EMAIL
            ? NotificationChannel.SMS
            : NotificationChannel.EMAIL;
    var handler =
        new OtpSendHandler(
            List.of(
                port,
                port(
                    other,
                    request -> {
                      throw new AssertionError("the other channel was used");
                    })),
            source,
            new NotificationRepository(worker),
            new NotificationMetrics(new SimpleMeterRegistry()),
            new UuidV7Generator(CLOCK),
            CLOCK);
    new JobRunner(
            new JobStore(worker),
            new JdbcTenantContext(worker, new DataSourceTransactionManager(worker)),
            List.of(handler),
            CLOCK,
            new Backoff(Duration.ofMinutes(1), Duration.ofHours(1), 0.0, () -> 0.0),
            1,
            LEASE)
        .runOnce();
  }

  private static UUID enqueue() {
    var tenants = new JdbcTenantContext(api, new DataSourceTransactionManager(api));
    var queue = new JdbcJobQueue(new JobStore(api), new UuidV7Generator(CLOCK), CLOCK, 5);
    return tenants.call(
        TenantScope.account(TENANT.environment(), TENANT.organizationId(), TENANT.accountId()),
        status ->
            queue.enqueue(
                JOB_TENANT, OtpSendHandler.TYPE, JobPayload.of(Map.of("signerId", signer))));
  }

  private static HikariDataSource pool(String role) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername(role);
    config.setPassword(database.passwordOf(role));
    config.setMaximumPoolSize(1);
    config.setConnectionTimeout(5_000);
    return new HikariDataSource(config);
  }

  private static String jobRow(UUID job) throws SQLException {
    return text(
        "SELECT concat_ws(' ', status, attempts, coalesce(last_error, '-')) FROM public.job"
            + " WHERE id = '"
            + job
            + "'");
  }

  private static int notifications() throws SQLException {
    return Integer.parseInt(text("SELECT count(*) FROM public.notification"));
  }

  private static String text(String sql) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      assertThat(result.next()).as("uma linha").isTrue();
      return result.getString(1);
    }
  }

  private static void execute(String sql) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String everyRow() throws SQLException {
    StringBuilder rows = new StringBuilder();
    List<String> tables = new ArrayList<>();
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result =
          statement.executeQuery(
              "SELECT format('%I.%I', table_schema, table_name) FROM information_schema.tables"
                  + " WHERE table_type = 'BASE TABLE'"
                  + " AND table_schema NOT IN ('pg_catalog', 'information_schema')")) {
        while (result.next()) {
          tables.add(result.getString(1));
        }
      }
      for (String table : tables) {
        try (ResultSet result = statement.executeQuery("SELECT t::text FROM " + table + " t")) {
          while (result.next()) {
            rows.append(result.getString(1)).append('\n');
          }
        }
      }
    }
    return rows.toString();
  }

  private interface Send {
    Accepted send(NotificationRequest request) throws Exception;
  }

  private static NotificationPort port(NotificationChannel channel, Send send) {
    return new NotificationPort() {
      @Override
      public NotificationChannel channel() {
        return channel;
      }

      @Override
      public NotificationProvider provider() {
        return NotificationProvider.LOCAL_SINK;
      }

      @Override
      public Duration deadline() {
        return Duration.ofSeconds(30);
      }

      @Override
      public Accepted send(NotificationRequest request) {
        try {
          return send.send(request);
        } catch (RuntimeException e) {
          throw e;
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }
    };
  }

  /** Sorteia o destino e o código a cada primeira fase. */
  private static final class Source implements NotificationContentSource {

    private final List<RecordedNotification> recorded = new ArrayList<>();
    private NotificationChannel channel = NotificationChannel.EMAIL;
    private Destination fixed;
    private Destination destination;
    private String code;
    private RuntimeException failure;
    private UUID recipient = signer;

    @Override
    public NotificationType type() {
      return NotificationType.OTP;
    }

    @Override
    public int maxAttempts() {
      return 5;
    }

    @Override
    public PreparedNotification prepare(Job job) {
      // Seis dígitos aparecem por acaso em ids e instantes; o código do teste tem letras. Ele cabe
      // numa linha do quoted-printable: partido em duas, escaparia da varredura.
      code = "sentinel" + UUID.randomUUID().toString().substring(24);
      NotificationRequest drawn = NotificationTestData.to(channel, code);
      destination = fixed == null ? drawn.destination() : fixed;
      return new PreparedNotification(
          recipient, fixed == null ? drawn : NotificationTestData.email(fixed.reveal(), code));
    }

    @Override
    public void recorded(Job job, RecordedNotification notification) {
      if (failure != null) {
        throw failure;
      }
      recorded.add(notification);
    }
  }
}
