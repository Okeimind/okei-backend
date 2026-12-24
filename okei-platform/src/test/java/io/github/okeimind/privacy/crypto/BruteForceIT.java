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
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Força bruta sobre o HMAC da trilha, na versão de serviço. O signatário de teste tem o telefone
 * cifrado e os HMACs do telefone, do CPF e da data de nascimento gravados no banco principal pelo
 * {@code app_worker}, com o {@link TrailHmac} e o {@link FieldCrypto}. Os espaços de busca são os
 * do {@link TrailAttacker}, gerados por código, com o valor verdadeiro dentro.
 *
 * <p>O atacante tem o banco principal, o keystore inteiro e o KMS. Ele desembrulha toda chave que
 * ainda existe, da conta do signatário e das outras, deriva a subchave da trilha por fora do
 * serviço e calcula o HMAC de cada valor de cada espaço. Antes da destruição ele acha os três
 * valores verdadeiros: é o controle positivo, que separa "chave destruída" de "busca errada".
 * Depois, com as chaves que restam, não acha nenhum.
 */
@Testcontainers
class BruteForceIT {

  private static final SecureRandom RANDOM = new SecureRandom();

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

  private static String anyOf(TrailAttacker.Space space) {
    return space.at().apply(RANDOM.nextInt(space.size()));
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
            anyOf(TrailAttacker.PHONES),
            anyOf(TrailAttacker.CPFS),
            anyOf(TrailAttacker.BIRTH_DATES));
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
    assertThat(TrailAttacker.search(row.phoneHmac(), before, TrailAttacker.PHONES))
        .as("controle positivo do telefone")
        .contains(truth.phone());
    assertThat(TrailAttacker.search(row.cpfHmac(), before, TrailAttacker.CPFS))
        .as("controle positivo do CPF")
        .contains(truth.cpf());
    assertThat(TrailAttacker.search(row.birthDateHmac(), before, TrailAttacker.BIRTH_DATES))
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
    assertThat(TrailAttacker.search(row.phoneHmac(), after, TrailAttacker.PHONES)).isEmpty();
    assertThat(TrailAttacker.search(row.cpfHmac(), after, TrailAttacker.CPFS)).isEmpty();
    assertThat(TrailAttacker.search(row.birthDateHmac(), after, TrailAttacker.BIRTH_DATES))
        .isEmpty();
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

  private static List<byte[]> attackerTrailSubkeys() throws SQLException {
    try (Connection admin = fixture.keystore().admin()) {
      return TrailAttacker.trailSubkeys(admin, fixture.kms());
    }
  }
}
