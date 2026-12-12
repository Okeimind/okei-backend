package io.github.okeimind.spikes.s2.signer;

import io.github.okeimind.spikes.s2.keystore.Keystore;
import io.github.okeimind.spikes.s2.keystore.SignerSubkeys;
import io.github.okeimind.spikes.s2.trail.AuditTrail;
import io.github.okeimind.spikes.s2.trail.TenantRef;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Cadastro do signatário: gera a chave no keystore, grava no banco principal o {@code key_ref} e os
 * campos cifrados e acrescenta à trilha o evento {@code signer.created} com o HMAC do telefone.
 */
public final class Signers {

  public static final String CREATED_EVENT = "signer.created";

  private final Keystore keystore;
  private final AuditTrail trail;

  public Signers(Keystore keystore, AuditTrail trail) {
    this.keystore = Objects.requireNonNull(keystore, "keystore");
    this.trail = Objects.requireNonNull(trail, "trail");
  }

  /** Signatário gravado: o id e o {@code key_ref} da chave dele. */
  public record Created(UUID signerId, UUID keyRef) {}

  /**
   * Cria o signatário. {@code api} é a transação de negócio do {@code app_api} com o contexto do
   * tenant aberto; o chamador faz o {@code COMMIT}. {@code keystoreConnection} é do {@code ks_app}.
   */
  public Created create(
      Connection api,
      Connection keystoreConnection,
      TenantRef tenant,
      String scope,
      String name,
      String phone)
      throws SQLException {
    UUID keyRef =
        keystore.createSignerKey(keystoreConnection, tenant.accountId(), tenant.environment());
    SignerSubkeys subkeys = keystore.subkeys(keystoreConnection, keyRef);
    UUID signerId = UUID.randomUUID();

    try (PreparedStatement statement =
        api.prepareStatement(
            "INSERT INTO signer (id, organization_id, account_id, environment, key_ref, name_enc,"
                + " phone_enc) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, signerId);
      statement.setObject(2, tenant.organizationId());
      statement.setObject(3, tenant.accountId());
      statement.setString(4, tenant.environment());
      statement.setObject(5, keyRef);
      statement.setBytes(6, SignerPii.encryptField(subkeys, signerId, "name_enc", name));
      statement.setBytes(7, SignerPii.encryptField(subkeys, signerId, "phone_enc", phone));
      statement.executeUpdate();
    }

    Map<String, @Nullable Object> data = new LinkedHashMap<>();
    data.put("signer_id", signerId.toString());
    data.put("key_ref", keyRef.toString());
    data.put("phone_hmac", SignerPii.hmacHex(subkeys.trailHmac(), phone));
    trail.append(api, tenant, scope, CREATED_EVENT, data);
    return new Created(signerId, keyRef);
  }
}
