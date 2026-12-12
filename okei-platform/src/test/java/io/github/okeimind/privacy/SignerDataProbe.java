package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.Aead;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Dado de teste do signatário no banco principal: o telefone cifrado com a subchave de campo e o
 * HMAC dele com a subchave da trilha, numa tabela só dos testes. Os telefones têm o DDD 00, que não
 * existe, e o espaço de busca é de {@value #SPACE} números, com o verdadeiro dentro dele.
 */
final class SignerDataProbe {

  static final int SPACE = 10_000;

  private SignerDataProbe() {}

  static String phone(int index) {
    return String.format(java.util.Locale.ROOT, "+550090000%04d", index);
  }

  static void createTable(Connection admin) throws SQLException {
    try (Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE TABLE public.signer_probe (key_ref uuid PRIMARY KEY, phone_hmac bytea NOT NULL,"
              + " phone_enc bytea NOT NULL)");
    }
  }

  static void insert(Connection admin, UUID keyRef, SignerSubkeys subkeys, String phone)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement("INSERT INTO public.signer_probe VALUES (?, ?, ?)")) {
      statement.setObject(1, keyRef);
      statement.setBytes(2, hmac(subkeys, phone));
      statement.setBytes(
          3,
          Aead.encrypt(
              Aead.key(subkeys.fieldEncryption()),
              phone.getBytes(StandardCharsets.UTF_8),
              aad(keyRef)));
      statement.executeUpdate();
    }
  }

  /** Linha do dado de teste: HMAC e texto cifrado, em bytes. */
  record Row(byte[] hmac, byte[] ciphertext) {}

  static Optional<Row> read(Connection admin, UUID keyRef) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT phone_hmac, phone_enc FROM public.signer_probe WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        return result.next()
            ? Optional.of(new Row(result.getBytes(1), result.getBytes(2)))
            : Optional.empty();
      }
    }
  }

  /** Decifra o telefone com a subchave de campo; vazio se não abre. */
  static Optional<String> decrypt(Row row, UUID keyRef, SignerSubkeys subkeys) {
    try {
      return Optional.of(
          new String(
              Aead.decrypt(Aead.key(subkeys.fieldEncryption()), row.ciphertext(), aad(keyRef)),
              StandardCharsets.UTF_8));
    } catch (Aead.AeadFailureException e) {
      return Optional.empty();
    }
  }

  /** Força bruta do atacante com o banco e as chaves que ele consegue abrir. */
  static Optional<String> bruteForce(Row row, Collection<SignerSubkeys> openable) {
    for (SignerSubkeys subkeys : openable) {
      for (int i = 0; i < SPACE; i++) {
        String candidate = phone(i);
        if (MessageDigest.isEqual(hmac(subkeys, candidate), row.hmac())) {
          return Optional.of(candidate);
        }
      }
    }
    return Optional.empty();
  }

  static byte[] hmac(SignerSubkeys subkeys, String value) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(subkeys.trailHmac(), "HmacSHA256"));
      return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] aad(UUID keyRef) {
    return ("signer_probe.phone_enc:" + keyRef).getBytes(StandardCharsets.UTF_8);
  }
}
