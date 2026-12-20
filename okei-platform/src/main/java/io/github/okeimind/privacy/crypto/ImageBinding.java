package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyEnvironment;
import java.util.Objects;
import java.util.UUID;

/**
 * Vínculo de uma imagem de evidência: o tenant e o ambiente, o {@code key_ref} do signatário e o id
 * da evidência. Na AAD v1, a linha é a de {@value #TABLE}, a coluna é {@value #COLUMN} (a que
 * aponta o objeto) e o uso é o de imagem; a imagem de uma evidência não abre com o id de outra.
 */
public record ImageBinding(
    KeyEnvironment environment, UUID organizationId, UUID accountId, UUID keyRef, UUID evidenceId) {

  public static final String TABLE = "evidence";
  public static final String COLUMN = "storage_key";

  public ImageBinding {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(accountId, "accountId");
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(evidenceId, "evidenceId");
  }

  /** Só a finalidade: tabela e coluna, sem o {@code key_ref}, o tenant nem o id da evidência. */
  @Override
  public String toString() {
    return "ImageBinding[" + TABLE + "." + COLUMN + "]";
  }

  byte[] aad() {
    return Aad.v1(
        Aad.USE_IMAGE, environment, organizationId, accountId, keyRef, evidenceId, TABLE, COLUMN);
  }
}
