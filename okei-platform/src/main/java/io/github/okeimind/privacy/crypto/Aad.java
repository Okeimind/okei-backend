package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyEnvironment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * AAD v1 da cifra de campo e de imagem, montada na hora e nunca gravada: {@code versão (1) || uso
 * (1) || ambiente (1) || organization_id (16) || account_id (16) || key_ref (16) || id da linha
 * (16) || tamanho da tabela (1) || tabela || tamanho da coluna (1) || coluna}. O ambiente usa o
 * mesmo byte do embrulho da chave; os UUIDs vão com os 16 bytes na ordem do UUID. O tamanho na
 * frente de cada nome tira a ambiguidade da concatenação.
 */
final class Aad {

  static final byte VERSION_1 = 0x01;
  static final byte USE_FIELD = 0x01;
  static final byte USE_IMAGE = 0x02;
  static final int MAX_NAME_BYTES = 63;

  /** Bytes da parte fixa: versão, uso, ambiente e quatro UUIDs. */
  private static final int FIXED_BYTES = 3 + 4 * 16;

  private Aad() {}

  static byte[] v1(
      byte use,
      KeyEnvironment environment,
      UUID organizationId,
      UUID accountId,
      UUID keyRef,
      UUID rowId,
      String table,
      String column) {
    byte[] tableBytes = table.getBytes(StandardCharsets.US_ASCII);
    byte[] columnBytes = column.getBytes(StandardCharsets.US_ASCII);
    ByteBuffer aad =
        ByteBuffer.allocate(FIXED_BYTES + 2 + tableBytes.length + columnBytes.length)
            .put(VERSION_1)
            .put(use)
            .put(environment.code());
    uuid(aad, organizationId);
    uuid(aad, accountId);
    uuid(aad, keyRef);
    uuid(aad, rowId);
    aad.put((byte) tableBytes.length).put(tableBytes);
    aad.put((byte) columnBytes.length).put(columnBytes);
    return aad.array();
  }

  /** Confere o nome físico: ASCII {@code [a-z0-9_]}, de 1 a 63 bytes. */
  static void checkName(InvalidBindingException.Part part, String name) {
    if (name.isEmpty()) {
      throw new InvalidBindingException(part, InvalidBindingException.Problem.EMPTY);
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
      if (!allowed) {
        throw new InvalidBindingException(part, InvalidBindingException.Problem.INVALID_CHARACTER);
      }
    }
    if (name.length() > MAX_NAME_BYTES) {
      throw new InvalidBindingException(part, InvalidBindingException.Problem.TOO_LONG);
    }
  }

  private static void uuid(ByteBuffer buffer, UUID value) {
    buffer.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
  }
}
