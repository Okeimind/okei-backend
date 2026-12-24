package io.github.okeimind.iam;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Emissão de credencial de organização pela ferramenta de operação: a primeira de cada ambiente e
 * as seguintes, inclusive num ambiente que já tem outra. Existe só no perfil {@code ops}.
 *
 * <p>Roda dentro de um {@code TenantContext.call} com o escopo {@code org} da organização no
 * ambiente da credencial. A chave sai do gerador de {@link ApiKeys}; só o {@code key_id} e o hash
 * do segredo vão ao banco. A credencial não tem conta nem expiração.
 */
public interface OrganizationCredentials {

  /** Nome gravado nas credenciais emitidas pela ferramenta. */
  String NAME = "Credencial de organização";

  /** Escopos de API da credencial de organização: todos os do contrato. */
  List<String> SCOPES =
      List.of(
          "accounts:manage",
          "credentials:manage",
          "envelopes:read",
          "envelopes:write",
          "files:write",
          "usage:read",
          "webhooks:manage");

  /**
   * Gera a chave, grava a credencial de organização no ambiente e devolve o id e a chave inteira,
   * que quem chama mostra uma única vez. O id é um UUIDv7 gerado por quem chama: o {@code iam} não
   * usa o gerador de UUIDv7, que é previsível.
   */
  Issued issue(UUID id, UUID organizationId, String environment, Instant createdAt);

  /**
   * Credencial emitida: o id, o {@code key_id} público, a chave e os escopos. O {@link #toString()}
   * não mostra a chave.
   *
   * @param id id da credencial
   * @param keyId {@code key_id} público da chave, que localiza a credencial e não autentica
   * @param key a chave inteira, para mostrar uma vez
   * @param scopes escopos gravados
   */
  record Issued(UUID id, String keyId, ApiKey key, List<String> scopes) {

    public Issued {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(keyId, "keyId");
      Objects.requireNonNull(key, "key");
      scopes = List.copyOf(scopes);
    }

    @Override
    public String toString() {
      return "Issued[key=redacted]";
    }
  }
}
