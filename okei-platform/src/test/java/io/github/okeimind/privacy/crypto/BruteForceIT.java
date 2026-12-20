package io.github.okeimind.privacy.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionActor;
import io.github.okeimind.privacy.DestructionFixture;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.Hkdf;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Força bruta sobre o HMAC da trilha, na versão de serviço. O signatário de teste tem o telefone
 * cifrado e os HMACs do telefone, do CPF e da data de nascimento gravados no banco principal pelo
 * {@code app_worker}, com o {@link TrailHmac} e o {@link FieldCrypto}. Cada espaço de busca tem
 * {@value #SPACE} valores gerados por código, com o verdadeiro dentro: telefones com o DDD 00, que
 * não existe, CPFs fictícios válidos e datas a partir de 1950-01-01.
 *
 * <p>O atacante tem o banco principal, o keystore inteiro e o KMS. Ele desembrulha toda chave que
 * ainda existe, da conta do signatário e das outras, deriva a subchave da trilha por fora do
 * serviço e calcula o HMAC de cada valor de cada espaço. Antes da destruição ele acha os três
 * valores verdadeiros: é o controle positivo, que separa "chave destruída" de "busca errada".
 * Depois, com as chaves que restam, não acha nenhum.
 */
@Testcontainers
class BruteForceIT {

  static final int SPACE = 10_000;

  private static final HexFormat HEX = HexFormat.of();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final LocalDate FIRST_BIRTH_DATE = LocalDate.of(1950, 1, 1);

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @TempDir static Path directory;

  private static DestructionFixture fixture;

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T10:00:00.500Z"), ZoneOffset.UTC);

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
    try (Connection admin = fixture.main().admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE TABLE public.brute_force_probe (id uuid PRIMARY KEY, key_ref uuid NOT NULL,"
              + " phone_enc bytea NOT NULL, phone_hmac text NOT NULL, cpf_hmac text NOT NULL,"
              + " birth_date_hmac text NOT NULL)");
      statement.execute("GRANT SELECT, INSERT ON public.brute_force_probe TO app_worker");
    }
  }

  static String phone(int index) {
    return String.format(Locale.ROOT, "+550090000%04d", index);
  }

  static String cpf(int index) {
    return Cpfs.of(index);
  }

  static String birthDate(int index) {
    return FIRST_BIRTH_DATE.plusDays(index).toString();
  }

  /** Os três valores verdadeiros do signatário, por índice em cada espaço. */
  private record Truth(String phone, String cpf, String birthDate) {}

  /** Linha gravada no banco principal. */
  private record Row(UUID keyRef, String phoneHmac, String cpfHmac, String birthDateHmac) {}

  @Test
  void bruteForceFindsTheValuesBeforeTheDestructionAndNothingAfter() throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    TrailHmac hmac = new TrailHmac(keys);
    FieldCrypto field = new FieldCrypto(keys, FieldCrypto.DEFAULT_MAX_BYTES);
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    UUID victim = keys.create(account, KeyEnvironment.PRODUCTION);
    for (int i = 0; i < 3; i++) {
      keys.create(account, KeyEnvironment.PRODUCTION);
      keys.create(UUID.randomUUID(), i == 0 ? KeyEnvironment.SANDBOX : KeyEnvironment.PRODUCTION);
    }
    Truth truth =
        new Truth(
            phone(RANDOM.nextInt(SPACE)),
            cpf(RANDOM.nextInt(SPACE)),
            birthDate(RANDOM.nextInt(SPACE)));
    UUID rowId = UUID.randomUUID();
    FieldBinding binding =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            organization,
            account,
            victim,
            "brute_force_probe",
            "phone_enc",
            rowId);
    try (Connection worker = fixture.worker().getConnection();
        PreparedStatement statement =
            worker.prepareStatement(
                "INSERT INTO public.brute_force_probe VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, rowId);
      statement.setObject(2, victim);
      statement.setBytes(3, field.encrypt(binding, truth.phone()));
      statement.setString(4, hmac.hmac(victim, truth.phone()));
      statement.setString(5, hmac.hmac(victim, truth.cpf()));
      statement.setString(6, hmac.hmac(victim, truth.birthDate()));
      statement.executeUpdate();
    }
    Row row = readRow(rowId);

    List<byte[]> before = attackerTrailSubkeys();
    assertThat(before).hasSize(7);
    assertThat(search(row.phoneHmac(), before, BruteForceIT::phone))
        .as("controle positivo do telefone")
        .contains(truth.phone());
    assertThat(search(row.cpfHmac(), before, BruteForceIT::cpf))
        .as("controle positivo do CPF")
        .contains(truth.cpf());
    assertThat(search(row.birthDateHmac(), before, BruteForceIT::birthDate))
        .as("controle positivo da data de nascimento")
        .contains(truth.birthDate());

    fixture
        .destruction(keys)
        .destroy(
            victim,
            KeyEnvironment.PRODUCTION,
            DestructionReason.DATA_SUBJECT,
            CLOCK.instant(),
            DestructionActor.platform());

    List<byte[]> after = attackerTrailSubkeys();
    assertThat(after).hasSize(6);
    assertThat(search(row.phoneHmac(), after, BruteForceIT::phone)).isEmpty();
    assertThat(search(row.cpfHmac(), after, BruteForceIT::cpf)).isEmpty();
    assertThat(search(row.birthDateHmac(), after, BruteForceIT::birthDate)).isEmpty();
    assertThatThrownBy(() -> hmac.hmac(victim, truth.phone()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThatThrownBy(() -> field.decrypt(binding, readCiphertext(rowId)))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }

  private static Row readRow(UUID id) throws SQLException {
    try (Connection admin = fixture.main().admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT key_ref, phone_hmac, cpf_hmac, birth_date_hmac"
                    + " FROM public.brute_force_probe WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new Row(
            result.getObject(1, UUID.class),
            result.getString(2),
            result.getString(3),
            result.getString(4));
      }
    }
  }

  private static byte[] readCiphertext(UUID id) throws SQLException {
    try (Connection admin = fixture.main().admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT phone_enc FROM public.brute_force_probe WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getBytes(1);
      }
    }
  }

  /**
   * O atacante lê o keystore inteiro pelo administrador, abre cada KEK com o KMS e cada chave com a
   * AAD da própria linha, e deriva a subchave da trilha com o rótulo público, sem o serviço.
   */
  private static List<byte[]> attackerTrailSubkeys() throws SQLException {
    Map<Integer, byte[]> keks = new HashMap<>();
    List<byte[]> subkeys = new ArrayList<>();
    try (Connection admin = fixture.keystore().admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result = statement.executeQuery("SELECT version, wrapped_data_key FROM kek")) {
        while (result.next()) {
          int version = result.getInt(1);
          keks.put(
              version,
              fixture.kms().unwrapDataKey(result.getBytes(2), KeyWrapping.dataKeyContext(version)));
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
          subkeys.add(Hkdf.subkey(signerKey, "trail-hmac-v1"));
        }
      }
    }
    return subkeys;
  }

  /** Busca o HMAC guardado no espaço inteiro, com cada subchave que o atacante abriu. */
  private static Optional<String> search(
      String stored, List<byte[]> subkeys, java.util.function.IntFunction<String> space)
      throws Exception {
    for (byte[] subkey : subkeys) {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(subkey, "HmacSHA256"));
      for (int i = 0; i < SPACE; i++) {
        String candidate = space.apply(i);
        String computed =
            HEX.formatHex(mac.doFinal(candidate.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        if (computed.equals(stored)) {
          return Optional.of(candidate);
        }
      }
    }
    return Optional.empty();
  }
}
