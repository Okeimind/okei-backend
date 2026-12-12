package io.github.okeimind.spikes.s2.shred;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.KeystoreDatabase;
import io.github.okeimind.spikes.s2.TrailDatabase;
import io.github.okeimind.spikes.s2.jcs.JsonText;
import io.github.okeimind.spikes.s2.keystore.Keystore;
import io.github.okeimind.spikes.s2.keystore.Keystore.SignerKeyUnavailableException;
import io.github.okeimind.spikes.s2.keystore.SignerSubkeys;
import io.github.okeimind.spikes.s2.signer.SignerPii;
import io.github.okeimind.spikes.s2.signer.Signers;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Destruição da chave de um signatário: as três lápides, a chave que deixa de abrir, as outras que
 * continuam, o cache de outra instância, a força bruta sem a chave e a repetição.
 *
 * <p>Cada teste usa um banco principal e um keystore novos, nos contêineres compartilhados.
 */
class ShreddingIT {

  private ShredFixture fx;

  @BeforeEach
  void setUp() throws SQLException {
    fx =
        ShredFixture.create(
            TrailDatabase.shared().newDatabase(), KeystoreDatabase.shared().newDatabase());
  }

  @Test
  void destructionWritesTheThreeTombstonesAndOnlyThatKeyStopsUnwrapping() throws SQLException {
    Signers.Created target = fx.createSigner(1);
    Signers.Created other1 = fx.createSigner(2);
    Signers.Created other2 = fx.createSigner(3);
    byte[] beforeOther1 = fx.unwrapFresh(other1.keyRef());
    fx.clock.advance(Duration.ofMinutes(5));
    // A instância que destrói tem a chave em cache, dentro da validade
    assertThat(fx.unwrap(target.keyRef())).hasSize(32);
    Tombstone tombstone = fx.shredder().destroy(target.keyRef(), Tombstone.Reason.PURGE);

    assertThat(fx.keyPresent(target.keyRef())).isFalse();
    assertThat(fx.logTombstone(target.keyRef())).isTrue();
    assertThat(fx.mainTombstone(target.keyRef())).isTrue();
    assertThat(fx.wormTombstone(target.keyRef())).isTrue();

    // O objeto no WORM só tem key_ref, data e motivo
    Map<String, @Nullable Object> json =
        JsonText.parseObject(
            new String(
                fx.wormStore.read("tombstones/" + target.keyRef() + ".json").orElseThrow(),
                StandardCharsets.UTF_8));
    assertThat(json)
        .containsOnlyKeys("key_ref", "destroyed_at", "reason")
        .containsEntry("key_ref", target.keyRef().toString())
        .containsEntry("destroyed_at", tombstone.destroyedAt().toString())
        .containsEntry("reason", "purge");

    // A chave não abre mais, nem na instância que tinha cache, nem numa nova
    assertThatThrownBy(() -> fx.unwrap(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThatThrownBy(() -> fx.unwrapFresh(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
    // As outras continuam
    assertThat(Arrays.equals(fx.unwrapFresh(other1.keyRef()), beforeOther1)).isTrue();
    assertThat(fx.unwrapFresh(other2.keyRef())).hasSize(32);
    assertThat(fx.destroyedKeysStillInKeystore()).isEmpty();
  }

  @Test
  void anotherInstanceKeepsTheDestroyedKeyInCacheForAtMostSixtySeconds() throws SQLException {
    Signers.Created target = fx.createSigner(1);
    Keystore otherNode = new Keystore(fx.kms, fx.clock);
    try (Connection ks = fx.keystoreDb.app()) {
      otherNode.unwrap(ks, target.keyRef());
    }
    Instant cachedAt = fx.clock.instant();

    fx.clock.advance(Duration.ofSeconds(10));
    fx.shredder().destroy(target.keyRef(), Tombstone.Reason.DATA_SUBJECT);

    // Antes de 60 s, a outra instância ainda serve a chave do cache
    fx.clock.set(cachedAt.plus(Duration.ofSeconds(59)).plusMillis(999));
    try (Connection ks = fx.keystoreDb.app()) {
      assertThat(otherNode.unwrap(ks, target.keyRef())).hasSize(32);
    }
    // Com 60 s, não serve mais
    fx.clock.set(cachedAt.plus(Keystore.CACHE_TTL));
    try (Connection ks = fx.keystoreDb.app()) {
      assertThatThrownBy(() -> otherNode.unwrap(ks, target.keyRef()))
          .isInstanceOf(SignerKeyUnavailableException.class);
    }
  }

  @Test
  void bruteForceOverTheSmallPhoneSpaceFindsTheValueOnlyWhileTheKeyExists() throws SQLException {
    int truePhone = 7_351;
    Signers.Created target = fx.createSigner(truePhone);
    fx.createSigner(11);
    fx.createSigner(12);
    String hmacInTrail = fx.phoneHmacInTrail(target.signerId());

    // Controle positivo: com as chaves que existem, a busca acha o telefone verdadeiro
    OptionalInt before = PhoneBruteForce.search(hmacInTrail, fx.attackerHmacKeys());
    assertThat(before.isPresent()).isTrue();
    assertThat(before.getAsInt()).isEqualTo(truePhone);

    fx.shredder().destroy(target.keyRef(), Tombstone.Reason.PURGE);

    // Mesma busca, mesmo espaço (com o telefone verdadeiro), com todas as chaves da conta que
    // restam no keystore e o KMS: nada confere
    assertThat(truePhone).isBetween(0, ShredFixture.PHONE_SPACE - 1);
    assertThat(fx.attackerHmacKeys()).hasSize(2);
    assertThat(PhoneBruteForce.search(hmacInTrail, fx.attackerHmacKeys()).isPresent()).isFalse();
  }

  @Test
  void encryptedFieldsOpenOnlyWhileTheKeyExists() throws SQLException {
    Signers.Created target = fx.createSigner(42);
    byte[][] fields = fx.encryptedFields(target.signerId());
    SignerSubkeys subkeys = SignerSubkeys.derive(fx.unwrapFresh(target.keyRef()));
    assertThat(SignerPii.decryptField(subkeys, target.signerId(), "phone_enc", fields[1]))
        .isEqualTo(ShredFixture.phone(42));
    assertThat(SignerPii.decryptField(subkeys, target.signerId(), "name_enc", fields[0]))
        .isEqualTo(ShredFixture.name(42));

    fx.shredder().destroy(target.keyRef(), Tombstone.Reason.PURGE);

    assertThatThrownBy(() -> fx.unwrapFresh(target.keyRef()))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }

  @Test
  void repeatingTheDestructionCompletesNothingNewAndKeepsTheFirstTombstones() throws SQLException {
    Signers.Created target = fx.createSigner(1);
    Tombstone first = fx.shredder().destroy(target.keyRef(), Tombstone.Reason.PURGE);
    byte[] wormObject = fx.wormStore.read("tombstones/" + target.keyRef() + ".json").orElseThrow();

    fx.clock.advance(Duration.ofHours(1));
    fx.shredder().destroy(target.keyRef(), Tombstone.Reason.DATA_SUBJECT);
    fx.clock.advance(Duration.ofHours(1));
    fx.shredder().apply(first);

    TombstoneUnion union = fx.union();
    assertThat(union.fromMain()).containsOnlyKeys(target.keyRef());
    assertThat(union.fromMain().get(target.keyRef())).isEqualTo(first);
    assertThat(union.fromKeystore())
        .containsExactly(Map.entry(target.keyRef(), first.destroyedAt()));
    assertThat(union.fromWorm()).containsExactly(Map.entry(target.keyRef(), first));
    assertThat(
            Arrays.equals(
                fx.wormStore.read("tombstones/" + target.keyRef() + ".json").orElseThrow(),
                wormObject))
        .isTrue();
    assertThat(fx.keyPresent(target.keyRef())).isFalse();

    // Aplicar a união de novo também não muda nada
    assertThat(fx.reapplyUnion()).isZero();
    assertThat(fx.reapplyUnion()).isZero();
    assertThat(fx.destroyedKeysStillInKeystore()).isEmpty();
  }

  @Test
  void destroyingAnUnknownKeyRefOnlyWritesTombstones() throws SQLException {
    UUID unknown = UUID.randomUUID();
    fx.shredder().destroy(unknown, Tombstone.Reason.PURGE);
    assertThat(fx.wormTombstone(unknown)).isTrue();
    assertThat(fx.mainTombstone(unknown)).isTrue();
    assertThat(fx.logTombstone(unknown)).isTrue();
  }
}
