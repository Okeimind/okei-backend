package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.SignerSubkeys;
import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.shared.WormPort;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

/**
 * Material de chave sem banco: HKDF da RFC 5869, subchaves, AAD do embrulho com os bytes fixos do
 * ambiente, nonce aleatório e as trocas de AAD que impedem abrir a chave fora do dono.
 */
class KeyMaterialTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Byte de cada ambiente na AAD. Valores fixos: mudar exige embrulhar todas as chaves de novo. */
  private static final byte PRODUCTION_BYTE = 0x01;

  private static final byte SANDBOX_BYTE = 0x02;

  // HKDF (RFC 5869, apêndice A)

  @Test
  void hkdfPassesTestCase1OfRfc5869() {
    byte[] ikm = HEX.parseHex("0b".repeat(22));
    byte[] salt = HEX.parseHex("000102030405060708090a0b0c");
    byte[] info = HEX.parseHex("f0f1f2f3f4f5f6f7f8f9");

    assertThat(HEX.formatHex(Hkdf.extract(salt, ikm)))
        .isEqualTo("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5");
    assertThat(HEX.formatHex(Hkdf.derive(ikm, salt, info, 42)))
        .isEqualTo(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
  }

  @Test
  void hkdfPassesTestCase3OfRfc5869WithoutSaltAndInfo() {
    byte[] ikm = HEX.parseHex("0b".repeat(22));

    assertThat(HEX.formatHex(Hkdf.extract(new byte[0], ikm)))
        .isEqualTo("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04");
    assertThat(HEX.formatHex(Hkdf.derive(ikm, new byte[0], new byte[0], 42)))
        .isEqualTo(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8");
  }

  @Test
  void subkeysAreDistinctPerLabelAndReproducibleAndDependOnTheKey() {
    byte[] key = TestMasterKeys.randomBytes(32);
    SignerSubkeys first = SignerSubkeys.derive(key);
    SignerSubkeys again = SignerSubkeys.derive(key.clone());
    SignerSubkeys other = SignerSubkeys.derive(TestMasterKeys.randomBytes(32));

    List<byte[]> three =
        List.of(first.trailHmac(), first.fieldEncryption(), first.imageEncryption());
    Set<String> distinct = new HashSet<>();
    three.forEach(subkey -> distinct.add(HEX.formatHex(subkey)));
    distinct.add(HEX.formatHex(key));
    assertThat(distinct).hasSize(4);
    assertThat(three).allSatisfy(subkey -> assertThat(subkey).hasSize(32));

    assertThat(again.trailHmac()).isEqualTo(first.trailHmac());
    assertThat(again.fieldEncryption()).isEqualTo(first.fieldEncryption());
    assertThat(again.imageEncryption()).isEqualTo(first.imageEncryption());
    assertThat(other.trailHmac()).isNotEqualTo(first.trailHmac());
    assertThat(other.fieldEncryption()).isNotEqualTo(first.fieldEncryption());
    assertThat(other.imageEncryption()).isNotEqualTo(first.imageEncryption());

    assertThat(first.trailHmac())
        .isEqualTo(Hkdf.derive(key, new byte[0], "trail-hmac-v1".getBytes(), 32));
    assertThat(first.fieldEncryption())
        .isEqualTo(Hkdf.derive(key, new byte[0], "field-enc-v1".getBytes(), 32));
    assertThat(first.imageEncryption())
        .isEqualTo(Hkdf.derive(key, new byte[0], "image-enc-v1".getBytes(), 32));
  }

  @Test
  void subkeysHideTheirBytesAndCanBeZeroed() {
    SignerSubkeys subkeys = SignerSubkeys.derive(TestMasterKeys.randomBytes(32));

    assertThat(subkeys.toString()).isEqualTo("SignerSubkeys[redacted]");
    subkeys.destroy();
    assertThat(subkeys.trailHmac()).containsOnly(0);
    assertThat(subkeys.fieldEncryption()).containsOnly(0);
    assertThat(subkeys.imageEncryption()).containsOnly(0);
    assertThatThrownBy(() -> SignerSubkeys.derive(new byte[31]))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // AAD e embrulho

  @Test
  void environmentBytesAreFixed() {
    assertThat(KeyEnvironment.PRODUCTION.code()).isEqualTo(PRODUCTION_BYTE);
    assertThat(KeyEnvironment.SANDBOX.code()).isEqualTo(SANDBOX_BYTE);
    assertThat(KeyEnvironment.values()).hasSize(2);
  }

  @Test
  void aadIsKeyRefAccountAndTheEnvironmentByteWithoutSeparator() {
    UUID keyRef = UUID.fromString("00112233-4455-4677-8899-aabbccddeeff");
    UUID account = UUID.fromString("0f0e0d0c-0b0a-4908-8706-050403020100");

    assertThat(HEX.formatHex(KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.PRODUCTION)))
        .isEqualTo("00112233445546778899aabbccddeeff" + "0f0e0d0c0b0a49088706050403020100" + "01");
    assertThat(HEX.formatHex(KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.SANDBOX)))
        .isEqualTo("00112233445546778899aabbccddeeff" + "0f0e0d0c0b0a49088706050403020100" + "02");
    assertThat(KeyWrapping.dataKeyContext(1)).isEqualTo("okei-kek-v1".getBytes());
    assertThat(KeyWrapping.dataKeyContext(12)).isEqualTo("okei-kek-v12".getBytes());
  }

  @Test
  void wrappedKeyIsNonceCiphertextAndTagIn60Bytes() {
    SecretKey kek = Aead.key(TestMasterKeys.randomBytes(32));
    byte[] signerKey = TestMasterKeys.randomBytes(32);
    byte[] aad =
        KeyWrapping.signerKeyAad(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION);

    byte[] wrapped = Aead.encrypt(kek, signerKey, aad);

    assertThat(wrapped).hasSize(60);
    assertThat(Arrays.copyOfRange(wrapped, 12, 44)).isNotEqualTo(signerKey);
    assertThat(Aead.decrypt(kek, wrapped, aad)).isEqualTo(signerKey);
  }

  /** Embrulho com nonce repetido: cada embrulho da mesma chave com a mesma AAD sorteia outro. */
  @Test
  void everyWrapUsesAFreshNonce() {
    SecretKey kek = Aead.key(TestMasterKeys.randomBytes(32));
    byte[] signerKey = TestMasterKeys.randomBytes(32);
    byte[] aad =
        KeyWrapping.signerKeyAad(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.SANDBOX);
    Set<ByteBuffer> nonces = new HashSet<>();
    Set<ByteBuffer> ciphertexts = new HashSet<>();

    for (int i = 0; i < 20_000; i++) {
      byte[] wrapped = Aead.encrypt(kek, signerKey, aad);
      nonces.add(ByteBuffer.wrap(Arrays.copyOf(wrapped, 12)));
      ciphertexts.add(ByteBuffer.wrap(wrapped));
    }

    assertThat(nonces).hasSize(20_000);
    assertThat(ciphertexts).hasSize(20_000);
  }

  @Test
  void wrappedKeyOpensOnlyWithTheSameKeyRefAccountEnvironmentAndKek() {
    SecretKey kek = Aead.key(TestMasterKeys.randomBytes(32));
    SecretKey otherKek = Aead.key(TestMasterKeys.randomBytes(32));
    UUID keyRef = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    byte[] signerKey = TestMasterKeys.randomBytes(32);
    byte[] wrapped =
        Aead.encrypt(
            kek, signerKey, KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.PRODUCTION));

    assertThat(
            Aead.decrypt(
                kek, wrapped, KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.PRODUCTION)))
        .isEqualTo(signerKey);
    List<byte[]> wrongAads =
        List.of(
            KeyWrapping.signerKeyAad(UUID.randomUUID(), account, KeyEnvironment.PRODUCTION),
            KeyWrapping.signerKeyAad(keyRef, UUID.randomUUID(), KeyEnvironment.PRODUCTION),
            KeyWrapping.signerKeyAad(account, keyRef, KeyEnvironment.PRODUCTION),
            KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.SANDBOX),
            new byte[0]);
    for (byte[] aad : wrongAads) {
      assertThatThrownBy(() -> Aead.decrypt(kek, wrapped, aad))
          .isInstanceOf(Aead.AeadFailureException.class)
          .hasMessage("AES-GCM authentication failed")
          .hasNoCause();
    }
    assertThatThrownBy(() ->
            Aead.decrypt(
                otherKek,
                wrapped,
                KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.PRODUCTION)))
        .isInstanceOf(Aead.AeadFailureException.class);
  }

  // Chaves da WORM montadas pela privacy

  @Test
  void privacyBuildsOnlyTombstoneKeysPerEnvironment() {
    UUID keyRef = UUID.fromString("0f1e2d3c-4b5a-4968-8776-655443322110");

    assertThat(TombstoneWormKeys.of(KeyEnvironment.PRODUCTION, keyRef))
        .isEqualTo("tombstones/production/0f1e2d3c-4b5a-4968-8776-655443322110");
    assertThat(TombstoneWormKeys.of(KeyEnvironment.SANDBOX, keyRef))
        .isEqualTo("tombstones/sandbox/0f1e2d3c-4b5a-4968-8776-655443322110");
    for (int i = 0; i < 100; i++) {
      String key = TombstoneWormKeys.of(KeyEnvironment.PRODUCTION, UUID.randomUUID());
      WormPort.requireValidKey(key);
      assertThat(key).startsWith("tombstones/").doesNotStartWith("checkpoints/");
    }
  }
}
