package io.github.okeimind.spikes.s2.trail;

import io.github.okeimind.spikes.s2.jcs.Jcs;
import io.github.okeimind.spikes.s2.jcs.JsonText;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Gravação e leitura da trilha pela conexão do chamador.
 *
 * <p>Os métodos não abrem nem fecham transação: rodam na transação de negócio do chamador, que
 * precisa estar com {@code autoCommit} desligado e com o contexto de tenant aberto por {@link
 * #openTenantContext}. A RLS das tabelas filtra pelo contexto; sem ele, nenhuma linha aparece e o
 * append falha.
 *
 * <p>O instante de cada evento vem do {@link Clock} injetado, lido depois da trava da cabeça, para
 * que {@code occurred_at} não volte no tempo dentro do escopo.
 */
public final class AuditTrail {

  private final Clock clock;

  public AuditTrail(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Abre o contexto de tenant da transação em curso, em escopo de conta. */
  public static void openTenantContext(Connection connection, TenantRef tenant)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT open_tenant_context('account', ?, ?, ?)")) {
      statement.setString(1, tenant.environment());
      statement.setObject(2, tenant.organizationId());
      statement.setObject(3, tenant.accountId());
      statement.execute();
    }
  }

  /** Cria a cabeça de um escopo novo, sem eventos. */
  public void openScope(Connection connection, TenantRef tenant, String scope) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO audit_chain (scope, organization_id, account_id, environment)"
                + " VALUES (?, ?, ?, ?)")) {
      statement.setString(1, scope);
      statement.setObject(2, tenant.organizationId());
      statement.setObject(3, tenant.accountId());
      statement.setString(4, tenant.environment());
      statement.executeUpdate();
    }
  }

  /**
   * Acrescenta um evento ao escopo: trava a cabeça com {@code SELECT ... FOR UPDATE}, grava o
   * evento com {@code seq = último + 1} e {@code prev_hash = último hash} e atualiza a cabeça.
   *
   * @throws IllegalStateException se a cabeça do escopo não existe ou não é visível no contexto
   */
  public AuditEvent append(
      Connection connection,
      TenantRef tenant,
      String scope,
      String type,
      Map<String, @Nullable Object> data)
      throws SQLException {
    long lastSeq;
    String lastHash;
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT last_seq, last_hash FROM audit_chain WHERE scope = ? FOR UPDATE")) {
      statement.setString(1, scope);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("chain head not found in the tenant context");
        }
        lastSeq = result.getLong(1);
        lastHash = result.getString(2);
      }
    }

    AuditEvent event = AuditEvent.create(scope, lastSeq + 1, lastHash, type, clock.instant(), data);

    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO audit_event (organization_id, account_id, environment, scope, seq,"
                + " prev_hash, event_type, occurred_at, data, hash)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)")) {
      statement.setObject(1, tenant.organizationId());
      statement.setObject(2, tenant.accountId());
      statement.setString(3, tenant.environment());
      statement.setString(4, event.scope());
      statement.setLong(5, event.seq());
      statement.setString(6, event.prevHash());
      statement.setString(7, event.type());
      statement.setTimestamp(8, Timestamp.from(event.occurredAt()));
      statement.setString(9, Jcs.canonicalString(event.data()));
      statement.setString(10, event.hash());
      statement.executeUpdate();
    }

    try (PreparedStatement statement =
        connection.prepareStatement(
            "UPDATE audit_chain SET last_seq = ?, last_hash = ? WHERE scope = ?")) {
      statement.setLong(1, event.seq());
      statement.setString(2, event.hash());
      statement.setString(3, scope);
      if (statement.executeUpdate() != 1) {
        throw new IllegalStateException("chain head update did not touch exactly one row");
      }
    }
    return event;
  }

  /** Eventos do escopo visíveis na conexão, em ordem de {@code seq}. */
  public static List<AuditEvent> readScope(Connection connection, String scope)
      throws SQLException {
    List<AuditEvent> events = new ArrayList<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT scope, seq, prev_hash, event_type, occurred_at, data::text, hash"
                + " FROM audit_event WHERE scope = ? ORDER BY seq")) {
      statement.setString(1, scope);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          events.add(
              new AuditEvent(
                  result.getString(1),
                  result.getLong(2),
                  result.getString(3),
                  result.getString(4),
                  result.getObject(5, OffsetDateTime.class).toInstant(),
                  JsonText.parseObject(result.getString(6)),
                  result.getString(7)));
        }
      }
    }
    return events;
  }
}
