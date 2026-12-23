package io.github.okeimind.webhooks;

import static io.github.okeimind.audit.AuditEventTypes.*;

import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.db.EnvelopeFixtures;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Apoio dos testes do outbox: organizações, contas e envelopes gravados pelo administrador, o
 * contexto de tenant aberto por SQL direto, os dados de trilha e os payloads válidos de cada tipo
 * de webhook.
 */
final class OutboxFixtures {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";

  /**
   * Os tipos de webhook esperados, fixos aqui e nunca lidos do catálogo que eles conferem, com os
   * campos de tipo do payload de cada um.
   */
  static final Map<String, List<String>> WEBHOOK_TYPES = webhookTypes();

  private OutboxFixtures() {}

  private static Map<String, List<String>> webhookTypes() {
    Map<String, List<String>> types = new LinkedHashMap<>();
    List<String> signer = List.of("signer_id", "signer_external_reference", "external_reference");
    types.put("envelope.created", List.of("status", "external_reference"));
    types.put("signer.viewed", concat(signer, "status"));
    types.put("otp.sent", concat(signer, "channel", "masked_destination"));
    types.put("signer.signed", concat(signer, "status"));
    types.put("signer.refused", concat(signer, "status"));
    types.put("envelope.canceled", List.of("status", "external_reference"));
    types.put("envelope.expired", List.of("status", "external_reference"));
    types.put("envelope.completed", List.of("status", "external_reference"));
    return java.util.Collections.unmodifiableMap(types);
  }

  private static List<String> concat(List<String> first, String... rest) {
    List<String> all = new ArrayList<>(first);
    all.addAll(List.of(rest));
    return List.copyOf(all);
  }

  /**
   * Referências do integrador dos payloads de teste, geradas a cada execução, com aspas, barra
   * invertida, acento, um caractere de 4 bytes e espaço e tabulação nas pontas, que precisam sair
   * do payload sem mudança.
   */
  static final String ENVELOPE_REFERENCE =
      " \tref \"envelope\" \\ ação \uD834\uDD1E " + UUID.randomUUID() + "\t ";

  static final String SIGNER_REFERENCE = " \tref signatário " + UUID.randomUUID() + "\t ";

  /** Payload de tipo de envelope sem os campos de tipo, só com a referência do envelope. */
  static OutboxPayload envelopePayload() {
    return OutboxPayload.empty().envelopeReference(ENVELOPE_REFERENCE);
  }

  /** Payload de tipo de signatário com o id e as duas referências, sem os outros campos. */
  static OutboxPayload signerPayload(UUID signerId) {
    return OutboxPayload.empty()
        .envelopeReference(ENVELOPE_REFERENCE)
        .signer(signerId)
        .signerReference(SIGNER_REFERENCE);
  }

  /** Conta de teste com a organização dela. */
  record Tenant(UUID organizationId, UUID accountId, String environment) {

    TenantScope account() {
      return TenantScope.account(environment, organizationId, accountId);
    }

    TenantScope org() {
      return TenantScope.org(environment, organizationId);
    }

    AuditActor actor() {
      return AuditActor.credential(UUID.randomUUID(), accountId);
    }
  }

  static UUID organization(MigratedPostgres database) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, id, "Organization " + id, OutboxApp.START);
    }
    return id;
  }

  static Tenant account(MigratedPostgres database, UUID organizationId, String environment)
      throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createAccount(
          admin, id, organizationId, environment, "Account " + id, OutboxApp.START);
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
          OutboxApp.START);
    }
  }

  /** Dados de trilha válidos para o tipo, com o signatário dado quando o tipo o pede. */
  static Map<String, Object> trailData(String type, UUID signerId) {
    return switch (type) {
      case SIGNER_ADDED,
          SIGNER_VIEWED,
          SIGNER_SIGNED,
          SIGNER_REFUSED,
          SIGNER_REMINDED,
          SIGNER_LINK_REISSUED,
          OTP_BLOCKED ->
          Map.of("signer_id", signerId.toString());
      case OTP_ATTEMPTED -> Map.of("signer_id", signerId.toString(), "verified", false);
      case OTP_SENT -> Map.of("signer_id", signerId.toString(), "channel", "email");
      default -> Map.of();
    };
  }

  /** Payload válido do tipo de webhook. */
  static OutboxPayload payload(String type, UUID signerId) {
    return switch (type) {
      case ENVELOPE_CREATED -> envelopePayload().status("in_progress");
      case ENVELOPE_CANCELED -> envelopePayload().status("canceled");
      case ENVELOPE_EXPIRED -> envelopePayload().status("expired");
      case ENVELOPE_COMPLETED -> envelopePayload().status("completed");
      case SIGNER_VIEWED -> signerPayload(signerId).status("viewed");
      case SIGNER_SIGNED -> signerPayload(signerId).status("signed");
      case SIGNER_REFUSED -> signerPayload(signerId).status("refused");
      case OTP_SENT ->
          signerPayload(signerId).channel("email").maskedDestination("c***@example.com");
      default -> envelopePayload().status("in_progress");
    };
  }

  private static final io.github.okeimind.shared.UuidV7Generator IDS =
      new io.github.okeimind.shared.UuidV7Generator(java.time.Clock.systemUTC());

  /** UUIDv7 novo, para inserções diretas. */
  static UUID v7() {
    return IDS.next();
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

  /** Linhas da consulta, cada uma com as colunas em texto separadas por espaço. */
  static List<String> rows(Connection connection, String sql, Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setObject(i + 1, parameters[i]);
      }
      try (ResultSet result = statement.executeQuery()) {
        List<String> rows = new ArrayList<>();
        int columns = result.getMetaData().getColumnCount();
        while (result.next()) {
          StringBuilder row = new StringBuilder();
          for (int c = 1; c <= columns; c++) {
            if (c > 1) {
              row.append(' ');
            }
            row.append(result.getString(c));
          }
          rows.add(row.toString());
        }
        return rows;
      }
    }
  }

  /** Um número da consulta. */
  static long count(Connection connection, String sql, Object... parameters) throws SQLException {
    return Long.parseLong(rows(connection, sql, parameters).getFirst());
  }

  /**
   * Payload no formato do escritor só com os ids, iguais às colunas da linha, como a restrição de
   * coerência do banco exige.
   */
  static String idsPayload(UUID eventId, String type, @Nullable UUID envelopeId, UUID accountId) {
    return "{\"event_id\": \""
        + eventId
        + "\", \"type\": \""
        + type
        + "\", \"envelope_id\": "
        + (envelopeId == null ? "null" : "\"" + envelopeId + "\"")
        + ", \"account_id\": \""
        + accountId
        + "\"}";
  }

  /** {@code INSERT} direto de uma linha de outbox com o payload só dos ids da linha. */
  static int insertOutbox(
      Connection connection,
      UUID eventId,
      UUID organizationId,
      UUID accountId,
      String environment,
      @Nullable UUID envelopeId,
      long sequence,
      String type)
      throws SQLException {
    return insertOutbox(
        connection,
        eventId,
        organizationId,
        accountId,
        environment,
        envelopeId,
        sequence,
        type,
        idsPayload(eventId, type, envelopeId, accountId));
  }

  /** {@code INSERT} direto de uma linha de outbox, com as colunas dadas. */
  static int insertOutbox(
      Connection connection,
      UUID eventId,
      UUID organizationId,
      UUID accountId,
      String environment,
      @Nullable UUID envelopeId,
      long sequence,
      String type,
      String payload)
      throws SQLException {
    return exec(
        connection,
        "INSERT INTO public.outbox_event (event_id, organization_id, account_id, environment,"
            + " envelope_id, sequence, type, payload, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, now())",
        eventId,
        organizationId,
        accountId,
        environment,
        envelopeId,
        sequence,
        type,
        payload);
  }
}
