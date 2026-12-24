package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KmsPort;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.Hkdf;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntFunction;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Atacante da força bruta sobre os HMACs da trilha: tem o banco principal, o keystore inteiro e o
 * KMS, abre toda chave que ainda existe, deriva a subchave da trilha por fora do serviço e procura
 * o HMAC guardado num espaço de busca gerado por código.
 */
public final class TrailAttacker {

  /** Rótulo público da subchave da trilha. */
  private static final String TRAIL_LABEL = "trail-hmac-v1";

  private static final LocalDate FIRST_BIRTH_DATE = LocalDate.of(1926, 1, 1);
  private static final LocalDate LAST_BIRTH_DATE = LocalDate.of(2025, 12, 31);

  /** 10.000 telefones com o DDD 00, que não existe. */
  public static final Space PHONES =
      new Space("telefones", 10_000, i -> String.format(Locale.ROOT, "+550090000%04d", i));

  /** 100.000 CPFs fictícios com dígito verificador válido. */
  public static final Space CPFS = new Space("CPFs", 100_000, Cpfs::of);

  /** Todas as datas de 1926-01-01 a 2025-12-31: 100 anos. */
  public static final Space BIRTH_DATES =
      new Space(
          "datas de nascimento",
          (int) ChronoUnit.DAYS.between(FIRST_BIRTH_DATE, LAST_BIRTH_DATE) + 1,
          i -> FIRST_BIRTH_DATE.plusDays(i).toString());

  /** Os 65.536 endereços de 198.18.0.0/16, faixa reservada a medição de rede. */
  public static final Space IPV4 =
      new Space("endereços IPv4", 65_536, i -> "198.18." + (i >> 8) + "." + (i & 0xff));

  /** 10.000 e-mails: 100 nomes por 100 sufixos, no domínio {@code example.com}. */
  public static final Space EMAILS =
      new Space(
          "e-mails",
          10_000,
          i -> String.format(Locale.ROOT, "signer%02d.user%02d@example.com", i / 100, i % 100));

  /** Grade de 100 por 100 pontos, com passo de 0,001 grau. */
  public static final Space GEOLOCATIONS =
      new Space(
          "pontos de geolocalização",
          10_000,
          i -> String.format(Locale.ROOT, "-12.9%02d000,-38.5%02d000", i / 100, i % 100));

  /** Espaço de busca: o tamanho e o valor de cada posição, já na forma que vai ao HMAC. */
  public record Space(String name, int size, IntFunction<String> at) {

    @Override
    public String toString() {
      return size + " " + name;
    }
  }

  private TrailAttacker() {}

  /**
   * Lê o keystore inteiro pelo administrador, abre cada KEK com o KMS e cada chave com a AAD da
   * própria linha, e deriva a subchave da trilha com o rótulo público, sem o serviço.
   */
  public static List<byte[]> trailSubkeys(Connection keystoreAdmin, KmsPort kms)
      throws SQLException {
    return List.copyOf(subkeys(keystoreAdmin, kms, TRAIL_LABEL).values());
  }

  /**
   * Como {@link #trailSubkeys}, só com a chave do {@code key_ref}; vazia se ela não existe mais.
   */
  public static List<byte[]> trailSubkeyOf(UUID keyRef, Connection keystoreAdmin, KmsPort kms)
      throws SQLException {
    byte[] subkey = subkeys(keystoreAdmin, kms, TRAIL_LABEL).get(keyRef);
    return subkey == null ? List.of() : List.of(subkey);
  }

  /** Todas as subchaves derivadas com o rótulo dado: com o rótulo errado, a busca não acha nada. */
  public static List<byte[]> subkeysWithLabel(Connection keystoreAdmin, KmsPort kms, String label)
      throws SQLException {
    return List.copyOf(subkeys(keystoreAdmin, kms, label).values());
  }

  private static Map<UUID, byte[]> subkeys(Connection keystoreAdmin, KmsPort kms, String label)
      throws SQLException {
    Map<Integer, byte[]> keks = new HashMap<>();
    Map<UUID, byte[]> subkeys = new LinkedHashMap<>();
    try (Statement statement = keystoreAdmin.createStatement()) {
      try (ResultSet result = statement.executeQuery("SELECT version, wrapped_data_key FROM kek")) {
        while (result.next()) {
          int version = result.getInt(1);
          keks.put(
              version, kms.unwrapDataKey(result.getBytes(2), KeyWrapping.dataKeyContext(version)));
        }
      }
      try (ResultSet result =
          statement.executeQuery(
              "SELECT key_ref, account_id, environment, wrapped_key, kek_version FROM signer_key")) {
        while (result.next()) {
          byte[] signerKey =
              Aead.decrypt(
                  Aead.key(keks.get(result.getInt(5))),
                  result.getBytes(4),
                  KeyWrapping.signerKeyAad(
                      result.getObject(1, UUID.class),
                      result.getObject(2, UUID.class),
                      KeyEnvironment.fromValue(result.getString(3))));
          subkeys.put(result.getObject(1, UUID.class), Hkdf.subkey(signerKey, label));
        }
      }
    }
    return subkeys;
  }

  /** Procura o HMAC guardado no espaço inteiro, com cada subchave aberta. */
  public static Optional<String> search(String stored, List<byte[]> subkeys, Space space) {
    byte[] target = HexFormat.of().parseHex(stored);
    try {
      for (byte[] subkey : subkeys) {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(subkey, "HmacSHA256"));
        for (int i = 0; i < space.size(); i++) {
          String candidate = space.at().apply(i);
          if (MessageDigest.isEqual(
              mac.doFinal(candidate.getBytes(StandardCharsets.UTF_8)), target)) {
            return Optional.of(candidate);
          }
        }
      }
      return Optional.empty();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
