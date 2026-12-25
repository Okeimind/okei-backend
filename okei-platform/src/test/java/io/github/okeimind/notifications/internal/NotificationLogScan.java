package io.github.okeimind.notifications.internal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.notifications.Destination;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.NotificationType;
import io.github.okeimind.notifications.PreparedNotification;
import io.github.okeimind.notifications.RecordedNotification;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer;
import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer.Recipient;
import io.github.okeimind.notifications.adapters.sink.Sinks;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.internal.jobs.Backoff;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobStore;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.ops.jobs.DebugLogs;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;

/**
 * Caminhos do envio para a varredura de log: o {@link JobRunner} e o tratador reais, os sinks sobre
 * um servidor SMTP que repete o endereço na resposta, e um banco simulado que repete na exceção os
 * valores que recebeu. Cada envio tem destino e código próprios, guardados como sentinelas em claro
 * e mascarados.
 */
public final class NotificationLogScan {

  private static final int MAX_ATTEMPTS = 3;
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);

  public final List<String> events = new ArrayList<>();
  public final List<String> controlEvents = new ArrayList<>();
  public final List<String> sentinels = new ArrayList<>();
  public final List<String> outcomes = new ArrayList<>();
  public final List<String> serverReplies = new ArrayList<>();
  public final List<String> meters = new ArrayList<>();

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private NotificationLogScan() {}

  public static NotificationLogScan run() throws IOException, SQLException {
    var scan = new NotificationLogScan();
    try (DebugLogs logs = DebugLogs.startWithTheRootAtTrace()) {
      for (NotificationChannel channel : NotificationChannel.values()) {
        scan.exercise(channel);
      }
      scan.events.addAll(logs.events());
    }
    try (DebugLogs logs = DebugLogs.startWithTheRootAtTrace()) {
      LoggerFactory.getLogger("io.github.okeimind.notifications.control")
          .warn("control value {}", scan.sentinels.getFirst());
      scan.controlEvents.add(String.join("\n", logs.events()));
    }
    scan.registry.getMeters().forEach(meter -> scan.meters.add(meter.getId() + "\n"));
    return scan;
  }

  private void exercise(NotificationChannel channel) throws IOException, SQLException {
    String code = "sentinel";
    for (Recipient recipient : Recipient.values()) {
      try (FakeSmtpServer server = FakeSmtpServer.start(recipient)) {
        String name = recipient.name().toLowerCase(java.util.Locale.ROOT);
        send(channel, name, server.port(), letters(code), 1, false);
        server.replies().lines().filter(reply -> reply.contains("@")).forEach(serverReplies::add);
      }
    }
    send(channel, "down", FakeSmtpServer.closedPort(), letters(code), 1, false);
    try (FakeSmtpServer server = FakeSmtpServer.start(Recipient.ACCEPTED)) {
      send(channel, "link", server.port(), letters(code) + ".example.com", 1, false);
      send(channel, "duplicate", server.port(), letters(code), 1, true);
      send(channel, "exhausted", server.port(), letters(code), MAX_ATTEMPTS + 1, false);
    }
  }

  /** Código só de letras, que a máscara de números do log não esconderia. */
  private static String letters(String prefix) {
    String address = NotificationTestData.address();
    return prefix + address.substring(0, address.indexOf('@'));
  }

  private void send(
      NotificationChannel channel,
      String name,
      int port,
      String code,
      int attempt,
      boolean duplicate)
      throws SQLException {
    NotificationRequest request = NotificationTestData.to(channel, code);
    Destination destination = request.destination();
    sentinels.add(destination.reveal());
    sentinels.add(code);
    sentinels.add(
        channel == NotificationChannel.EMAIL
            ? destination.reveal().substring(0, destination.reveal().indexOf('@'))
            : destination.reveal().substring(1));
    sentinels.add(destination.masked());

    UUID id = UUID.randomUUID();
    var claimed =
        new ClaimedJob(
            id,
            OtpSendHandler.TYPE,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "production",
            attempt,
            UUID.randomUUID());
    JobStore store = mock(JobStore.class);
    when(store.claim(eq(OtpSendHandler.TYPE), anyInt(), any()))
        .thenReturn(List.of(claimed))
        .thenReturn(List.of());
    when(store.find(id))
        .thenReturn(
            Optional.of(
                new StoredJob(OtpSendHandler.TYPE, JobPayload.empty(), "running", attempt, 8)));
    when(store.complete(any(), any())).thenReturn(true);
    List<String> errors = new ArrayList<>();
    when(store.reschedule(any(), any(), any()))
        .thenAnswer(invocation -> errors.add(invocation.getArgument(2)));
    when(store.fail(any(), any(), any()))
        .thenAnswer(invocation -> errors.add(invocation.getArgument(2)));

    var handler =
        new OtpSendHandler(
            List.of(
                Sinks.local(NotificationChannel.EMAIL, port),
                Sinks.local(NotificationChannel.SMS, port)),
            new FixedSource(request),
            new NotificationRepository(database(duplicate)),
            new NotificationMetrics(registry),
            new UuidV7Generator(CLOCK),
            CLOCK);
    new JobRunner(
            store,
            tenants(),
            List.of(handler),
            CLOCK,
            new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
            1,
            Duration.ofMinutes(5))
        .runOnce(OtpSendHandler.TYPE);
    outcomes.add(
        channel.value()
            + " "
            + name
            + ": "
            + (errors.isEmpty() ? "done" : errors.stream().collect(Collectors.joining(","))));
  }

  private static TenantContext tenants() {
    TenantContext tenants = mock(TenantContext.class, Mockito.CALLS_REAL_METHODS);
    doAnswer(invocation ->
            invocation
                .<TransactionCallback<?>>getArgument(2)
                .doInTransaction(new SimpleTransactionStatus()))
        .when(tenants)
        .call(any(), any(), any());
    doAnswer(invocation ->
            invocation
                .<TransactionCallback<?>>getArgument(1)
                .doInTransaction(new SimpleTransactionStatus()))
        .when(tenants)
        .call(any(), any());
    return tenants;
  }

  /** Banco simulado. No conflito, a mensagem repete os textos gravados, como faz o PostgreSQL. */
  private static DataSource database(boolean duplicate) throws SQLException {
    PreparedStatement statement = mock(PreparedStatement.class);
    List<String> texts = new ArrayList<>();
    doAnswer(invocation -> texts.add(invocation.getArgument(1)))
        .when(statement)
        .setString(anyInt(), any());
    when(statement.executeUpdate())
        .thenAnswer(invocation -> {
          if (duplicate) {
            throw new SQLException("duplicate key value: " + texts, "23505");
          }
          return 1;
        });
    Connection connection = mock(Connection.class);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    DataSource database = mock(DataSource.class);
    when(database.getConnection()).thenReturn(connection);
    return database;
  }

  private record FixedSource(NotificationRequest request) implements NotificationContentSource {

    @Override
    public NotificationType type() {
      return NotificationType.OTP;
    }

    @Override
    public int maxAttempts() {
      return MAX_ATTEMPTS;
    }

    @Override
    public PreparedNotification prepare(Job job) {
      return new PreparedNotification(UUID.randomUUID(), request);
    }

    @Override
    public void recorded(Job job, RecordedNotification notification) {}
  }
}
