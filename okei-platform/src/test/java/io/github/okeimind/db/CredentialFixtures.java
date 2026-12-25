package io.github.okeimind.db;

import io.github.okeimind.iam.ApiKeys;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.internal.SecureApiKeyGenerator;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Credenciais de API de teste. A chave nasce pelo gerador de produção a cada execução, e a linha é
 * gravada pelo administrador do banco, que ignora a RLS e grava também a credencial já revogada, o
 * que nenhum papel de runtime faz.
 */
public final class CredentialFixtures {

  private static final ApiKeys KEYS = new SecureApiKeyGenerator();

  private CredentialFixtures() {}

  /**
   * Credencial gravada, com a chave e o segredo em claro para os testes de ataque. O {@code
   * toString()} não mostra a chave nem o hash.
   */
  public record Credential(
      UUID id,
      UUID organizationId,
      @Nullable UUID accountId,
      String environment,
      String keyId,
      String key,
      byte[] secretHash) {

    /** Segredo: o texto da chave depois do ponto. */
    public String secret() {
      return key.substring(key.indexOf('.') + 1);
    }

    /**
     * O que uma varredura de log procura: chave, segredo, {@code key_id} e hash, inteiros e em
     * pedaços, em texto e codificados.
     */
    public Set<String> traces() {
      Set<String> traces = new LinkedHashSet<>();
      traces.add(key);
      traces.add(URLEncoder.encode(key, StandardCharsets.UTF_8));
      traces.add(secret());
      traces.add(secret().substring(0, 16));
      traces.add(keyId);
      traces.add(keyId.substring(0, 16));
      traces.add(HexFormat.of().formatHex(secretHash).substring(0, 16));
      traces.add(HexFormat.of().withUpperCase().formatHex(secretHash).substring(0, 16));
      traces.add(Base64.getEncoder().encodeToString(secretHash).substring(0, 16));
      traces.add(
          Base64.getUrlEncoder().withoutPadding().encodeToString(secretHash).substring(0, 16));
      traces.add(
          Base64.getEncoder()
              .encodeToString(key.getBytes(StandardCharsets.US_ASCII))
              .substring(0, 16));
      return traces;
    }

    @Override
    public String toString() {
      return "Credential[" + environment + ", redacted]";
    }
  }

  /** Dados da linha que variam entre os testes. */
  public record Spec(
      UUID organizationId,
      @Nullable UUID accountId,
      String environment,
      List<String> scopes,
      Instant createdAt,
      @Nullable Instant expiresAt,
      @Nullable Instant revokedAt) {

    public static Spec of(
        UUID organizationId, @Nullable UUID accountId, String environment, Instant createdAt) {
      return new Spec(
          organizationId,
          accountId,
          environment,
          accountId == null
              ? List.of("accounts:manage", "envelopes:read")
              : List.of("envelopes:read", "envelopes:write"),
          createdAt,
          null,
          null);
    }

    public Spec expiringAt(Instant instant) {
      return new Spec(
          organizationId, accountId, environment, scopes, createdAt, instant, revokedAt);
    }

    public Spec revokedAt(Instant instant) {
      return new Spec(
          organizationId, accountId, environment, scopes, createdAt, expiresAt, instant);
    }

    public Spec withScopes(List<String> newScopes) {
      return new Spec(
          organizationId, accountId, environment, newScopes, createdAt, expiresAt, revokedAt);
    }
  }

  /** Gera a chave pelo gerador de produção e grava a credencial como administrador. */
  public static Credential create(Connection admin, Spec spec) throws SQLException {
    GeneratedApiKey generated = KEYS.generate(spec.environment());
    UUID id = UUID.randomUUID();
    insert(admin, id, spec, generated.keyId(), generated.secretHash().bytes());
    return new Credential(
        id,
        spec.organizationId(),
        spec.accountId(),
        spec.environment(),
        generated.keyId(),
        generated.key().reveal(),
        generated.secretHash().bytes());
  }

  /** Grava a linha com o key_id e o hash dados, na conexão recebida. */
  public static void insert(
      Connection connection, UUID id, Spec spec, String keyId, byte[] secretHash)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO public.api_credential (id, organization_id, account_id, environment,"
                + " name, key_id, secret_sha256, scopes, expires_at, revoked_at, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, spec.organizationId());
      statement.setObject(3, spec.accountId(), Types.OTHER);
      statement.setString(4, spec.environment());
      statement.setString(5, "credential");
      statement.setString(6, keyId);
      statement.setBytes(7, secretHash);
      statement.setArray(8, connection.createArrayOf("text", spec.scopes().toArray()));
      statement.setTimestamp(9, timestamp(spec.expiresAt()));
      statement.setTimestamp(10, timestamp(spec.revokedAt()));
      statement.setTimestamp(11, Timestamp.from(spec.createdAt()));
      statement.executeUpdate();
    }
  }

  private static @Nullable Timestamp timestamp(@Nullable Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }
}
