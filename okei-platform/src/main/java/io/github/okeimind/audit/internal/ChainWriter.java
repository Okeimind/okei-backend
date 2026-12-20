package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditRejectedException;
import io.github.okeimind.audit.AuditRejectedException.Reason;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Escrita da trilha na transação de quem chama ({@code MANDATORY}): sem transação, o proxy recusa
 * antes de qualquer SQL. Toda falha do banco vira {@link AuditRejectedException} só com o SQLSTATE,
 * sem a causa, porque o texto do PostgreSQL pode trazer a linha recusada.
 */
public class ChainWriter {

  /** SQLSTATE de violação de unicidade. */
  private static final String UNIQUE_VIOLATION = "23505";

  private final AuditChainRepository chains;
  private final TenantContext tenants;
  private final Clock clock;

  public ChainWriter(AuditChainRepository chains, TenantContext tenants, Clock clock) {
    this.chains = Objects.requireNonNull(chains, "chains");
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void start(AuditScope scope) {
    TenantScope tenant = tenants.currentScope();
    @Nullable UUID accountId =
        switch (scope.type()) {
          case ORGANIZATION -> {
            if (tenant.level() != TenantScope.Level.ORG
                || !scope.id().equals(tenant.organizationId())) {
              throw new AuditRejectedException(Reason.SCOPE_MISMATCH);
            }
            yield null;
          }
          case ACCOUNT -> {
            if (tenant.level() == TenantScope.Level.ACCOUNT
                && !scope.id().equals(tenant.accountId())) {
              throw new AuditRejectedException(Reason.SCOPE_MISMATCH);
            }
            yield scope.id();
          }
          case ENVELOPE -> {
            if (tenant.level() != TenantScope.Level.ACCOUNT) {
              throw new AuditRejectedException(Reason.SCOPE_MISMATCH);
            }
            yield tenant.accountId();
          }
        };
    try {
      chains.insertHead(tenant.environment(), scope, tenant.organizationId(), accountId);
    } catch (DataAccessException e) {
      String state = sqlState(e);
      throw new AuditRejectedException(
          UNIQUE_VIOLATION.equals(state) ? Reason.CHAIN_EXISTS : Reason.WRITE_FAILED, state);
    }
  }

  /**
   * Trava a cabeça, grava o evento e avança a cabeça, nessa ordem, que é a que os gatilhos da
   * cadeia exigem. O instante vem do relógio depois da trava, truncado em milissegundos.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public AppendedEvent append(
      AuditScope scope,
      String type,
      Map<String, ? extends @Nullable Object> data,
      AuditActor actor) {
    TenantScope tenant = tenants.currentScope();
    String environment = tenant.environment();
    try {
      AuditChainRepository.Head head =
          chains
              .lockHead(environment, scope)
              .orElseThrow(() -> new AuditRejectedException(Reason.CHAIN_NOT_FOUND));
      Instant occurredAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
      HashedEvent event =
          new HashedEvent(
              head.organizationId(),
              head.accountId(),
              environment,
              scope,
              head.lastSeq() + 1,
              head.lastHash(),
              type,
              occurredAt,
              actor.type(),
              actor.id(),
              actor.onBehalfOf(head.accountId()),
              data);
      String hash = EventHash.of(event);
      chains.deferHeadCheck();
      chains.insertEvent(event, hash);
      if (chains.advanceHead(environment, scope, event.seq(), hash) != 1) {
        throw new AuditRejectedException(Reason.WRITE_FAILED);
      }
      return new AppendedEvent(environment, scope, event.seq(), hash, type);
    } catch (DataAccessException e) {
      throw new AuditRejectedException(Reason.WRITE_FAILED, sqlState(e));
    }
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
