package io.github.okeimind.spikes.s2.shred;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.KeystoreDatabase;
import io.github.okeimind.spikes.s2.Pitr;
import io.github.okeimind.spikes.s2.TrailDatabase;
import io.github.okeimind.spikes.s2.keystore.Aead;
import io.github.okeimind.spikes.s2.keystore.Keystore.SignerKeyUnavailableException;
import io.github.okeimind.spikes.s2.keystore.SignerSubkeys;
import io.github.okeimind.spikes.s2.signer.SignerPii;
import io.github.okeimind.spikes.s2.signer.Signers;
import io.github.okeimind.spikes.s2.worm.WormStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.OptionalInt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Restaurações depois da destruição de uma chave, com PITR de verdade: backup-base e WAL arquivado
 * do banco principal e do keystore, cada um no seu contêiner, e um servidor restaurado até o ponto
 * {@code before_purge}, marcado antes da destruição.
 *
 * <p>Cada teste sobe os dois contêineres, cria três signatários, tira os backups-base, marca o
 * ponto, avança o relógio um dia, destrói a chave de um dos signatários e arquiva o WAL. O WORM
 * fica num diretório fora dos dois bancos e nenhuma restauração o toca.
 */
class RestoreIT {

  private static final String BEFORE_PURGE = "before_purge";
  private static final int TRUE_PHONE = 7_351;

  private TrailDatabase main;
  private KeystoreDatabase keystore;
  private Pitr mainPitr;
  private Pitr keystorePitr;
  private ShredFixture fx;
  private Signers.Created target;
  private Signers.Created other;
  private Signers.Created createdAfterTheBackup;
  private String hmacInTrail;
  private byte[][] fieldsBefore;
  private byte[] otherKeyBefore;
  private byte[] targetSignerKeyRow;

  @BeforeEach
  void destroyOneKeyAfterTheBackups() throws Exception {
    main = TrailDatabase.startArchiving();
    keystore = KeystoreDatabase.startArchiving();
    mainPitr = new Pitr(main.container());
    keystorePitr = new Pitr(keystore.container());
    fx = ShredFixture.create(main, keystore);

    target = fx.createSigner(TRUE_PHONE);
    other = fx.createSigner(2);
    fx.createSigner(3);
    hmacInTrail = fx.phoneHmacInTrail(target.signerId());
    fieldsBefore = fx.encryptedFields(target.signerId());
    otherKeyBefore = fx.unwrapFresh(other.keyRef());
    targetSignerKeyRow = signerKeyRow(keystore, target);

    mainPitr.baseBackup();
    keystorePitr.baseBackup();
    // Gravado depois do backup-base: só volta se o WAL for reaplicado até o ponto
    createdAfterTheBackup = fx.createSigner(4);
    mainPitr.restorePoint(BEFORE_PURGE);
    keystorePitr.restorePoint(BEFORE_PURGE);

    fx.clock.advance(Duration.ofDays(1));
    fx.shredder().destroy(target.keyRef(), Tombstone.Reason.PURGE);
    assertThat(fx.keyPresent(target.keyRef())).isFalse();

    mainPitr.archiveCurrentWal();
    keystorePitr.archiveCurrentWal();
  }

  @AfterEach
  void stopContainers() {
    if (main != null) {
      main.container().stop();
    }
    if (keystore != null) {
      keystore.close();
    }
  }

  private TrailDatabase restoredMain() throws Exception {
    return main.at(mainPitr.restore(BEFORE_PURGE, "okei"));
  }

  private KeystoreDatabase restoredKeystore() throws Exception {
    return keystore.at(keystorePitr.restore(BEFORE_PURGE, "okei_keystore"));
  }

  /** Busca do atacante com todas as chaves da conta presentes no keystore e o KMS. */
  private static boolean bruteForceFinds(ShredFixture view, String hmac) throws SQLException {
    OptionalInt found = PhoneBruteForce.search(hmac, view.attackerHmacKeys());
    return found.isPresent() && found.getAsInt() == TRUE_PHONE;
  }

  @Test
  void mainRestoredToBeforeThePurgeBringsCiphertextAndHmacButNotTheKey() throws Exception {
    ShredFixture view = fx.at(restoredMain(), keystore);

    // O principal voltou mesmo para antes do expurgo, com o WAL reaplicado até o ponto
    assertThat(view.mainTombstone(target.keyRef())).isFalse();
    assertThat(view.encryptedFields(createdAfterTheBackup.signerId())).hasNumberOfRows(2);
    // Traz key_ref, HMAC e colunas cifradas, iguais aos de antes
    assertThat(view.phoneHmacInTrail(target.signerId())).isEqualTo(hmacInTrail);
    byte[][] fields = view.encryptedFields(target.signerId());
    assertThat(Arrays.equals(fields[0], fieldsBefore[0])).isTrue();
    assertThat(Arrays.equals(fields[1], fieldsBefore[1])).isTrue();

    // Mas a chave não existe no keystore, que não foi restaurado
    assertThatThrownBy(() -> view.unwrapFresh(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    // Os dados cifrados continuam ilegíveis com qualquer chave que resta
    SignerSubkeys otherSubkeys = SignerSubkeys.derive(view.unwrapFresh(other.keyRef()));
    assertThatThrownBy(
            () -> SignerPii.decryptField(otherSubkeys, target.signerId(), "phone_enc", fields[1]))
        .isInstanceOf(Aead.AeadFailureException.class);
    assertThat(bruteForceFinds(view, hmacInTrail)).isFalse();

    // Verificação nomeada: nenhuma chave destruída existe no keystore
    TombstoneUnion union = view.union();
    assertThat(union.fromMain()).doesNotContainKey(target.keyRef());
    assertThat(union.fromKeystore()).containsKey(target.keyRef());
    assertThat(union.fromWorm()).containsKey(target.keyRef());
    assertThat(view.destroyedKeysStillInKeystore()).isEmpty();

    // Repetir a destruição a partir da lápide do WORM devolve a lápide ao principal restaurado
    view.shredder().apply(union.fromWorm().get(target.keyRef()));
    assertThat(view.mainTombstone(target.keyRef())).isTrue();
  }

  @Test
  void combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain() throws Exception {
    ShredFixture view = fx.at(restoredMain(), restoredKeystore());

    // As duas bases voltaram para antes, com o WAL reaplicado até o ponto: a chave existe de novo
    // e abre os dados
    assertThat(view.keyPresent(target.keyRef())).isTrue();
    assertThat(view.keyPresent(createdAfterTheBackup.keyRef())).isTrue();
    assertThat(view.encryptedFields(createdAfterTheBackup.signerId())).hasNumberOfRows(2);
    SignerSubkeys back = SignerSubkeys.derive(view.unwrapFresh(target.keyRef()));
    assertThat(SignerPii.decryptField(back, target.signerId(), "phone_enc", fieldsBefore[1]))
        .isEqualTo(ShredFixture.phone(TRUE_PHONE));
    assertThat(bruteForceFinds(view, hmacInTrail)).isTrue();

    // Só o WORM tem a lápide
    TombstoneUnion union = view.union();
    assertThat(union.fromMain()).isEmpty();
    assertThat(union.fromKeystore()).isEmpty();
    assertThat(union.fromWorm()).containsOnlyKeys(target.keyRef());

    // Controle negativo: sem aplicar a união, a verificação de invariante falha
    assertThat(view.destroyedKeysStillInKeystore()).containsExactly(target.keyRef());

    assertThat(view.reapplyUnion()).isEqualTo(1);

    assertThat(view.destroyedKeysStillInKeystore()).isEmpty();
    assertThat(view.logTombstone(target.keyRef())).isTrue();
    assertThatThrownBy(() -> view.unwrapFresh(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThat(bruteForceFinds(view, hmacInTrail)).isFalse();
    assertThat(Arrays.equals(view.unwrapFresh(other.keyRef()), otherKeyBefore)).isTrue();
  }

  @Test
  void onlyTheMainTombstoneSurvivesAndTheUnionStillRemovesTheKey() throws Exception {
    // Keystore restaurado para antes; principal atual; WORM sem as lápides
    ShredFixture view =
        fx.at(main, restoredKeystore()).withWorm(new WormStore(ShredFixture.newWormDirectory()));
    assertThat(view.keyPresent(target.keyRef())).isTrue();

    TombstoneUnion union = view.union();
    assertThat(union.fromMain()).containsOnlyKeys(target.keyRef());
    assertThat(union.fromKeystore()).isEmpty();
    assertThat(union.fromWorm()).isEmpty();
    assertThat(view.destroyedKeysStillInKeystore()).containsExactly(target.keyRef());

    assertThat(view.reapplyUnion()).isEqualTo(1);
    assertThat(view.destroyedKeysStillInKeystore()).isEmpty();
    assertThatThrownBy(() -> view.unwrapFresh(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }

  @Test
  void onlyTheKeystoreTombstoneLogSurvivesAndTheUnionStillRemovesTheKey() throws Exception {
    // Principal restaurado para antes; WORM sem as lápides; no keystore, só a tabela signer_key
    // volta de uma cópia lógica tirada antes da destruição (restauração parcial de tabela)
    restoreSignerKeyRow(keystore, targetSignerKeyRow, target);
    ShredFixture view =
        fx.at(restoredMain(), keystore).withWorm(new WormStore(ShredFixture.newWormDirectory()));
    assertThat(view.keyPresent(target.keyRef())).isTrue();

    TombstoneUnion union = view.union();
    assertThat(union.fromMain()).isEmpty();
    assertThat(union.fromKeystore()).containsOnlyKeys(target.keyRef());
    assertThat(union.fromWorm()).isEmpty();
    assertThat(view.destroyedKeysStillInKeystore()).containsExactly(target.keyRef());

    assertThat(view.reapplyUnion()).isEqualTo(1);
    assertThat(view.destroyedKeysStillInKeystore()).isEmpty();
    assertThatThrownBy(() -> view.unwrapFresh(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }

  /** Cópia lógica da linha de {@code signer_key}: a chave embrulhada, sem a chave em claro. */
  private static byte[] signerKeyRow(KeystoreDatabase db, Signers.Created signer)
      throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, signer.keyRef());
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBytes(1);
      }
    }
  }

  private void restoreSignerKeyRow(KeystoreDatabase db, byte[] wrapped, Signers.Created signer)
      throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO signer_key"
                    + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                    + " VALUES (?, ?, 'production', ?, 1, now())")) {
      statement.setObject(1, signer.keyRef());
      statement.setObject(2, fx.tenant.accountId());
      statement.setBytes(3, wrapped);
      statement.executeUpdate();
    }
  }
}
