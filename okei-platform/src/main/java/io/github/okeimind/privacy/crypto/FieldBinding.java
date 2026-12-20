package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyEnvironment;
import java.util.Objects;
import java.util.UUID;

/**
 * Vínculo de um campo cifrado: o tenant e o ambiente da linha, o {@code key_ref} do signatário
 * dono, o id da linha (o UUIDv7 gerado antes do {@code INSERT}) e o par tabela e coluna, com os
 * nomes físicos do banco. Tudo entra na AAD v1; o texto cifrado posto em outra linha, tabela,
 * coluna, conta, organização ou ambiente não abre.
 *
 * <p>Tabela e coluna são ASCII {@code [a-z0-9_]}, de 1 a 63 bytes, conferidos aqui, antes de cifrar
 * e de decifrar ({@link InvalidBindingException}).
 */
public record FieldBinding(
    KeyEnvironment environment,
    UUID organizationId,
    UUID accountId,
    UUID keyRef,
    String table,
    String column,
    UUID rowId) {

  public FieldBinding {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(accountId, "accountId");
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(table, "table");
    Objects.requireNonNull(column, "column");
    Objects.requireNonNull(rowId, "rowId");
    Aad.checkName(InvalidBindingException.Part.TABLE, table);
    Aad.checkName(InvalidBindingException.Part.COLUMN, column);
  }

  /**
   * Só a finalidade: tabela e coluna. O {@code key_ref}, o tenant e o id da linha ficam fora, para
   * um log do vínculo não juntar o {@code key_ref} ao nome do campo.
   */
  @Override
  public String toString() {
    return "FieldBinding[" + table + "." + column + "]";
  }

  byte[] aad() {
    return Aad.v1(
        Aad.USE_FIELD, environment, organizationId, accountId, keyRef, rowId, table, column);
  }
}
