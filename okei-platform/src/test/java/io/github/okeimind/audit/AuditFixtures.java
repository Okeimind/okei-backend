package io.github.okeimind.audit;

import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.db.EnvelopeFixtures;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Apoio dos testes da trilha: organizações e contas gravadas pelo administrador, o contexto de
 * tenant aberto por SQL direto, os ataques por papel e a leitura dos eventos gravados com o hash
 * recalculado.
 */
final class AuditFixtures {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";

  /** Instante inicial dos relógios simulados. */
  static final Instant START = Instant.parse("2026-12-12T10:00:00Z");

  private AuditFixtures() {}

  /** Conta de teste com a organização dela. */
  record Tenant(UUID organizationId, UUID accountId, String environment) {

    TenantScope account() {
      return TenantScope.account(environment, organizationId, accountId);
    }

    TenantScope org() {
      return TenantScope.org(environment, organizationId);
    }
  }

  static UUID organization(MigratedPostgres database) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, id, "Organization " + id, START);
    }
    return id;
  }

  static Tenant account(MigratedPostgres database, UUID organizationId, String environment)
      throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createAccount(admin, id, organizationId, environment, "Account " + id, START);
    }
    return new Tenant(organizationId, id, environment);
  }

  /** Envelope da conta, só a linha de {@code envelope}, gravado pelo administrador. */
  static UUID envelope(MigratedPostgres database, Tenant tenant) throws SQLException {
    try (Connection admin = database.admin()) {
      return EnvelopeFixtures.envelopeRow(
          admin,
          new EnvelopeFixtures.Tenant(
              tenant.organizationId(), tenant.accountId(), tenant.environment()),
          START);
    }
  }

  // SQL direto

  /** Abre o contexto de tenant na transação corrente da conexão. */
  static void openContext(Connection connection, TenantScope scope) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT public.open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope.level() == TenantScope.Level.ORG ? "org" : "account");
      statement.setString(2, scope.environment());
      statement.setObject(3, scope.organizationId());
      statement.setObject(4, scope.accountId(), Types.OTHER);
      statement.execute();
    }
  }

  /** Trabalho com SQL direto numa conexão. */
  @FunctionalInterface
  interface SqlWork {
    void run(Connection connection) throws SQLException;
  }

  /**
   * Roda o trabalho numa transação do papel, com o contexto de tenant aberto quando dado, e devolve
   * o SQLSTATE da falha, ou nulo se tudo passou. Sem {@code commit}, a transação é desfeita.
   */
  static @Nullable String failureOf(
      MigratedPostgres database,
      String role,
      @Nullable TenantScope context,
      boolean commit,
      SqlWork work)
      throws SQLException {
    try (Connection connection =
        role.equals("admin") ? database.admin() : database.connectAs(role)) {
      connection.setAutoCommit(false);
      try {
        if (context != null) {
          openContext(connection, context);
        }
        work.run(connection);
        if (commit) {
          connection.commit();
        } else {
          connection.rollback();
        }
        return null;
      } catch (SQLException e) {
        connection.rollback();
        return e.getSQLState();
      }
    }
  }

  /** Executa um comando com parâmetros e devolve as linhas afetadas. */
  static int exec(Connection connection, String sql, @Nullable Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        if (parameters[i] == null) {
          statement.setNull(i + 1, Types.OTHER);
        } else {
          statement.setObject(i + 1, parameters[i]);
        }
      }
      return statement.executeUpdate();
    }
  }

  /** Grava um evento por SQL direto, com o hash dado. */
  static int insertEvent(
      Connection connection,
      String environment,
      AuditScope scope,
      long seq,
      UUID organizationId,
      @Nullable UUID accountId,
      @Nullable String prevHash,
      String hash)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                + " actor_type, actor_id, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?,"
                + " 'signer.signed', date_trunc('milliseconds', now()), 'operator', ?, '{}'::jsonb)")) {
      statement.setString(1, environment);
      statement.setString(2, scope.type().value());
      statement.setObject(3, scope.id());
      statement.setLong(4, seq);
      statement.setObject(5, organizationId);
      statement.setObject(6, accountId, Types.OTHER);
      statement.setString(7, prevHash);
      statement.setString(8, hash);
      statement.setString(9, UUID.randomUUID().toString());
      return statement.executeUpdate();
    }
  }

  /** Hash qualquer no formato da coluna, diferente a cada chamada. */
  static String someHash() {
    return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
  }

  static long count(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getLong(1);
    }
  }

  /** SQLSTATE da primeira {@link SQLException} na cadeia de causas. */
  static @Nullable String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql) {
        return sql.getSQLState();
      }
    }
    return null;
  }

  /** Evento como gravado, com o payload lido de volta do {@code jsonb}. */
  record StoredEvent(
      String environment,
      AuditScope scope,
      long seq,
      UUID organizationId,
      @Nullable UUID accountId,
      @Nullable String prevHash,
      String hash,
      String type,
      Instant occurredAt,
      ActorType actorType,
      String actorId,
      @Nullable UUID onBehalfOf,
      String payload) {

    /** O evento como o hash o cobre, montado só a partir da linha. */
    @SuppressWarnings("unchecked")
    HashedEvent hashed() {
      return new HashedEvent(
          organizationId,
          accountId,
          environment,
          scope,
          seq,
          prevHash,
          type,
          occurredAt,
          actorType,
          actorId,
          onBehalfOf,
          (Map<String, @Nullable Object>) Jcs.parse(payload));
    }

    String recomputedHash() {
      return EventHash.of(hashed());
    }
  }

  /** Eventos do escopo visíveis na conexão, em ordem de {@code seq}. */
  static List<StoredEvent> events(Connection connection, String environment, AuditScope scope)
      throws SQLException {
    List<StoredEvent> events = new ArrayList<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT seq, organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                + " actor_type, actor_id, on_behalf_of, payload::text FROM public.audit_event"
                + " WHERE environment = ? AND scope_type = ? AND scope_id = ? ORDER BY seq")) {
      statement.setString(1, environment);
      statement.setString(2, scope.type().value());
      statement.setObject(3, scope.id());
      try (ResultSet row = statement.executeQuery()) {
        while (row.next()) {
          events.add(
              new StoredEvent(
                  environment,
                  scope,
                  row.getLong(1),
                  row.getObject(2, UUID.class),
                  row.getObject(3, UUID.class),
                  row.getString(4),
                  row.getString(5),
                  row.getString(6),
                  row.getObject(7, OffsetDateTime.class).toInstant(),
                  actorType(row.getString(8)),
                  row.getString(9),
                  row.getObject(10, UUID.class),
                  row.getString(11)));
        }
      }
    }
    return events;
  }

  /** Cabeça do escopo como gravada: {@code last_seq} e {@code last_hash}, ou vazia. */
  static List<String> head(Connection connection, String environment, AuditScope scope)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT last_seq::text, coalesce(last_hash, '') FROM public.audit_chain"
                + " WHERE environment = ? AND scope_type = ? AND scope_id = ?")) {
      statement.setString(1, environment);
      statement.setString(2, scope.type().value());
      statement.setObject(3, scope.id());
      try (ResultSet row = statement.executeQuery()) {
        return row.next() ? List.of(row.getString(1), row.getString(2)) : List.of();
      }
    }
  }

  private static ActorType actorType(String value) {
    for (ActorType type : ActorType.values()) {
      if (type.value().equals(value)) {
        return type;
      }
    }
    throw new IllegalStateException("unknown actor type");
  }
}
