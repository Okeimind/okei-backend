package io.github.okeimind.ops;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.webhooks.OutboxPayload;
import io.github.okeimind.webhooks.OutboxRejectedException;
import io.github.okeimind.webhooks.OutboxWriter;
import io.github.okeimind.webhooks.internal.outbox.CheckedOutboxWriter;
import io.github.okeimind.webhooks.internal.outbox.OutboxRepository;
import io.github.okeimind.webhooks.internal.outbox.OutboxRows;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Caminhos de falha do {@code INSERT} no outbox para a varredura de log: chave duplicada, recusa de
 * política e restrição, pelo escritor real sobre um driver simulado. Cada comando falha com a
 * mensagem que o PostgreSQL monta, com a linha inteira ({@code Failing row contains (...)}) feita
 * dos valores ligados, e o SQLSTATE do caso. O payload leva um destino mascarado com canário,
 * gerado por código. Cada exceção é registrada no log com a exceção anexada, como faria um chamador
 * descuidado.
 */
final class OutboxWriteLogScan {

  private static final Logger CALLER =
      LoggerFactory.getLogger("io.github.okeimind.envelopes.caller");
  private static final SecureRandom RANDOM = new SecureRandom();

  /** SQLSTATEs dos caminhos: chave duplicada, política e restrição. */
  static final List<String> STATES = List.of("23505", "42501", "23514");

  final List<String> lines = new ArrayList<>();
  final List<String> exceptionTexts = new ArrayList<>();
  final List<String> driverMessages = new ArrayList<>();
  final List<String> eventIds = new ArrayList<>();
  final String canary = "c" + (100_000 + RANDOM.nextInt(900_000)) + "***@example.test";
  private String state = STATES.getFirst();

  static OutboxWriteLogScan run() {
    OutboxWriteLogScan scan = new OutboxWriteLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    TenantScope tenant = TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID());
    Clock clock = Clock.fixed(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);
    OutboxWriter writer =
        new CheckedOutboxWriter(
            new OutboxRows(
                new OutboxRepository(failingDataSource()),
                fixedContext(tenant),
                new UuidV7Generator(clock),
                clock));
    AppendedEvent sent =
        new AppendedEvent(
            "production", AuditScope.envelope(UUID.randomUUID()), 5, "0".repeat(64), "otp.sent");
    // O canário vai no destino mascarado e nas duas referências do integrador.
    OutboxPayload payload =
        OutboxPayload.empty()
            .envelopeReference("ref " + canary)
            .signer(UUID.randomUUID())
            .signerReference("ref " + canary)
            .channel("email")
            .maskedDestination(canary);
    for (String failure : STATES) {
      state = failure;
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        writer.outbox(sent, payload);
        throw new AssertionError("the failure path did not fail");
      } catch (OutboxRejectedException e) {
        exceptionTexts.add(KeyMaterialLogScan.textOf(e));
        CALLER.warn("outbox write failed: " + e, e);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
    }
  }

  private static TenantContext fixedContext(TenantScope tenant) {
    return new TenantContext() {
      @Override
      public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
        throw new UnsupportedOperationException();
      }

      @Override
      public <T extends @Nullable Object> T call(
          TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
        throw new UnsupportedOperationException();
      }

      @Override
      public TenantScope currentScope() {
        return tenant;
      }

      @Override
      public <T extends @Nullable Object> T switchScope(
          TenantScope scope, java.util.function.Supplier<T> work) {
        throw new UnsupportedOperationException("the scope switch is only for the ops tool");
      }
    };
  }

  private DataSource failingDataSource() {
    InvocationHandler dataSource =
        (proxy, method, arguments) ->
            switch (method.getName()) {
              case "getConnection" -> connection();
              case "isWrapperFor" -> false;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == arguments[0];
              case "toString" -> "failing data source";
              default -> null;
            };
    return (DataSource)
        Proxy.newProxyInstance(
            DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, dataSource);
  }

  private Connection connection() {
    InvocationHandler connection =
        (proxy, method, arguments) ->
            switch (method.getName()) {
              case "prepareStatement" -> statement((String) arguments[0], (Connection) proxy);
              case "getMetaData" -> metaData();
              case "getAutoCommit" -> true;
              case "isClosed", "isReadOnly", "isWrapperFor" -> false;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == arguments[0];
              case "toString" -> "failing connection";
              default -> null;
            };
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, connection);
  }

  private static java.sql.DatabaseMetaData metaData() {
    InvocationHandler metaData =
        (proxy, method, arguments) -> {
          Class<?> type = method.getReturnType();
          if (type == String.class) {
            return "PostgreSQL";
          }
          if (type == boolean.class) {
            return false;
          }
          if (type == int.class) {
            return 0;
          }
          return null;
        };
    return (java.sql.DatabaseMetaData)
        Proxy.newProxyInstance(
            java.sql.DatabaseMetaData.class.getClassLoader(),
            new Class<?>[] {java.sql.DatabaseMetaData.class},
            metaData);
  }

  private PreparedStatement statement(String sql, Connection owner) {
    Map<Integer, Object> values = new TreeMap<>();
    InvocationHandler statement =
        (proxy, method, arguments) -> {
          String name = method.getName();
          if (name.startsWith("set")
              && arguments != null
              && arguments.length >= 2
              && arguments[0] instanceof Integer index) {
            values.put(index, arguments[1]);
            return null;
          }
          return switch (name) {
            case "executeUpdate", "execute", "executeLargeUpdate" -> {
              eventIds.add(String.valueOf(values.get(1)));
              String message =
                  "ERROR: new row for relation \"outbox_event\" violates a constraint\n"
                      + "  Detail: Failing row contains ("
                      + String.join(", ", values.values().stream().map(String::valueOf).toList())
                      + ").";
              driverMessages.add(message);
              throw new SQLException(message, state);
            }
            case "isClosed", "isWrapperFor" -> false;
            case "getUpdateCount" -> -1;
            case "getConnection" -> owner;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == arguments[0];
            case "toString" -> sql;
            default -> null;
          };
        };
    return (PreparedStatement)
        Proxy.newProxyInstance(
            PreparedStatement.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            statement);
  }
}
