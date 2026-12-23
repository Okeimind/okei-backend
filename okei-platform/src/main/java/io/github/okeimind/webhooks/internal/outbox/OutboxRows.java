package io.github.okeimind.webhooks.internal.outbox;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditCatalog;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.webhooks.OutboxEvent;
import io.github.okeimind.webhooks.OutboxRejectedException;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Gravação do outbox na transação de quem chama ({@code MANDATORY}): sem transação, o proxy recusa
 * antes de qualquer SQL. Toda recusa sai deste método, pelo proxy, e marca a transação de quem
 * chama para desfazer: o tipo fora da lista, o escopo que não é de envelope, o payload fora da
 * lista do tipo e o contexto de tenant errado, todos antes do SQL, e a falha do banco. A falha do
 * banco vira {@link OutboxRejectedException} só com o SQLSTATE, sem a causa, porque o texto do
 * PostgreSQL pode trazer a linha recusada.
 */
public class OutboxRows {

  private final OutboxRepository repository;
  private final TenantContext tenants;
  private final UuidV7Generator ids;
  private final Clock clock;

  public OutboxRows(
      OutboxRepository repository, TenantContext tenants, UuidV7Generator ids, Clock clock) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.ids = Objects.requireNonNull(ids, "ids");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Confere o tipo, o escopo, os campos e o contexto e grava o evento com o tenant do contexto, o
   * envelope e o {@code seq} do {@code append}, um id novo e o instante do relógio, truncado em
   * microssegundos como o banco guarda.
   *
   * @param eventId recebe o id gerado antes do {@code INSERT}, para o log de uma recusa
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public OutboxEvent write(
      AppendedEvent appended, Map<String, @Nullable String> fields, UUID[] eventId) {
    String type = appended.type();
    OutboxFields.TypeFields expected =
        AuditCatalog.isWebhook(type) ? OutboxFields.of(type).orElse(null) : null;
    if (expected == null) {
      throw new OutboxRejectedException(Reason.NOT_WEBHOOK_TYPE);
    }
    if (appended.scope().type() != AuditScope.Type.ENVELOPE) {
      throw new OutboxRejectedException(Reason.NOT_ENVELOPE_SCOPE);
    }
    OutboxFields.check(expected, fields);
    TenantScope tenant = tenants.currentScope();
    UUID accountId = tenant.accountId();
    if (tenant.level() != TenantScope.Level.ACCOUNT
        || accountId == null
        || !tenant.environment().equals(appended.environment())) {
      throw new OutboxRejectedException(Reason.SCOPE_MISMATCH);
    }
    UUID id = ids.next();
    eventId[0] = id;
    UUID envelopeId = appended.scope().id();
    Instant createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Map<String, @Nullable Object> payload = new LinkedHashMap<>();
    payload.put("event_id", id.toString());
    payload.put("type", appended.type());
    payload.put("envelope_id", envelopeId.toString());
    payload.put("account_id", accountId.toString());
    payload.putAll(fields);
    try {
      repository.insert(
          new OutboxRepository.Row(
              id,
              tenant.organizationId(),
              accountId,
              tenant.environment(),
              envelopeId,
              appended.seq(),
              appended.type(),
              Jcs.canonicalString(payload),
              createdAt));
    } catch (DataAccessException e) {
      throw new OutboxRejectedException(Reason.WRITE_FAILED, sqlState(e));
    }
    return new OutboxEvent(id, envelopeId, appended.seq(), appended.type());
  }

  /** SQLSTATE da primeira {@link SQLException} na cadeia de causas, sem a mensagem. */
  private static @Nullable String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return null;
  }
}
