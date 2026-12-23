package io.github.okeimind.audit;

import io.github.okeimind.privacy.crypto.TrailHmac;
import java.util.Objects;
import java.util.UUID;

/**
 * HMAC de um campo pessoal para a trilha: normaliza o valor pela regra do campo ({@link
 * PersonalField}) e calcula o HMAC com a subchave da trilha do signatário, pelo {@link TrailHmac}
 * da {@code privacy}. O resultado é o valor dos campos {@link AuditCatalog.Shape#HMAC} do catálogo.
 */
public final class AuditHmac {

  private final TrailHmac hmac;

  public AuditHmac(TrailHmac hmac) {
    this.hmac = Objects.requireNonNull(hmac, "hmac");
  }

  /**
   * HMAC do valor normalizado.
   *
   * @throws IllegalArgumentException com o valor fora da forma do campo
   * @throws io.github.okeimind.privacy.crypto.CryptoException se a chave do signatário não está
   *     disponível ou o texto é recusado
   */
  public String of(UUID keyRef, PersonalField field, String value) {
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(field, "field");
    return hmac.hmac(keyRef, field.normalize(value));
  }

  @Override
  public String toString() {
    return "AuditHmac";
  }
}
