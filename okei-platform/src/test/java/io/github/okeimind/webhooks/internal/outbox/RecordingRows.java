package io.github.okeimind.webhooks.internal.outbox;

import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * O escritor real sobre um repositório que guarda as linhas em memória, ou que falha como o
 * PostgreSQL falharia, com a linha inteira na mensagem. Sem banco e sem Spring.
 */
final class RecordingRows {

  static final Instant NOW = Instant.parse("2026-12-12T10:00:00.123456789Z");

  final List<OutboxRepository.Row> rows = new ArrayList<>();
  final List<String> driverMessages = new ArrayList<>();
  final TenantScope tenant;
  final CheckedOutboxWriter writer;
  private @Nullable String failWith;

  RecordingRows(TenantScope tenant) {
    this.tenant = tenant;
    OutboxRepository repository =
        new OutboxRepository(new DriverManagerDataSource()) {
          @Override
          public void insert(Row row) {
            if (failWith != null) {
              String message =
                  "ERROR: violation\n  Detail: Failing row contains ("
                      + row.eventId()
                      + ", "
                      + row.type()
                      + ", "
                      + row.payload()
                      + ").";
              driverMessages.add(message);
              throw new DataIntegrityViolationException(
                  "PreparedStatementCallback; SQL [INSERT]; " + message,
                  new SQLException(message, failWith));
            }
            rows.add(row);
          }
        };
    TenantContext context =
        new TenantContext() {
          @Override
          public <T extends @Nullable Object> T call(
              TenantScope scope, TransactionCallback<T> work) {
            throw new UnsupportedOperationException();
          }

          @Override
          public <T extends @Nullable Object> T call(
              TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
            throw new UnsupportedOperationException();
          }

          @Override
          public TenantScope currentScope() {
            return RecordingRows.this.tenant;
          }

          @Override
          public <T extends @Nullable Object> T switchScope(
              TenantScope scope, java.util.function.Supplier<T> work) {
            throw new UnsupportedOperationException("the scope switch is only for the ops tool");
          }
        };
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    writer =
        new CheckedOutboxWriter(
            new OutboxRows(repository, context, new UuidV7Generator(clock), clock));
  }

  static RecordingRows forAccount(String environment) {
    return new RecordingRows(
        TenantScope.account(environment, UUID.randomUUID(), UUID.randomUUID()));
  }

  /** Faz o próximo {@code INSERT} falhar com o SQLSTATE dado. */
  RecordingRows failing(String sqlState) {
    failWith = sqlState;
    return this;
  }

  /** Roda o trabalho como se houvesse transação ativa na thread. */
  static <T> T inTransaction(Supplier<T> work) {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      return work.get();
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }
}
