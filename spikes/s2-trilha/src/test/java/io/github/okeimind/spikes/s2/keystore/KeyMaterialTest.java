package io.github.okeimind.spikes.s2.keystore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

/**
 * Embrulho AES-256-GCM, HKDF e subchaves, sem banco. As asserções sobre bytes de chave comparam por
 * igualdade e não imprimem os valores; só os vetores públicos da RFC 5869 aparecem numa falha.
 */
class KeyMaterialTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SecureRandom RANDOM = new SecureRandom();

  private static byte[] randomKey() {
    byte[] key = new byte[32];
    RANDOM.nextBytes(key);
    return key;
  }

  @Test
  void hkdfMatchesTheRfc5869Vectors() {
    // Caso 1 da RFC 5869, apêndice A.1
    byte[] okm1 =
        Hkdf.derive(
            HEX.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            HEX.parseHex("000102030405060708090a0b0c"),
            HEX.parseHex("f0f1f2f3f4f5f6f7f8f9"),
            42);
    assertThat(HEX.formatHex(okm1))
        .isEqualTo(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
    // Caso 3, apêndice A.3: sal e info vazios
    byte[] okm3 =
        Hkdf.derive(
            HEX.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            new byte[0],
            new byte[0],
            42);
    assertThat(HEX.formatHex(okm3))
        .isEqualTo(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8");
  }

  @Test
  void subkeysAreDistinctPerLabelAndReproducible() {
    byte[] signerKey = randomKey();
    SignerSubkeys first = SignerSubkeys.derive(signerKey);
    SignerSubkeys second = SignerSubkeys.derive(signerKey.clone());

    assertThat(Arrays.equals(first.trailHmac(), second.trailHmac())).isTrue();
    assertThat(Arrays.equals(first.fieldEnc(), second.fieldEnc())).isTrue();
    assertThat(Arrays.equals(first.imageEnc(), second.imageEnc())).isTrue();

    assertThat(Arrays.equals(first.trailHmac(), first.fieldEnc())).isFalse();
    assertThat(Arrays.equals(first.trailHmac(), first.imageEnc())).isFalse();
    assertThat(Arrays.equals(first.fieldEnc(), first.imageEnc())).isFalse();
    assertThat(Arrays.equals(first.trailHmac(), signerKey)).isFalse();

    // Os rótulos são os da arquitetura, aplicados como info do HKDF sem sal
    byte[] expected =
        Hkdf.derive(
            signerKey, new byte[0], "trail-hmac-v1".getBytes(StandardCharsets.US_ASCII), 32);
    assertThat(Arrays.equals(first.trailHmac(), expected)).isTrue();

    SignerSubkeys other = SignerSubkeys.derive(randomKey());
    assertThat(Arrays.equals(first.trailHmac(), other.trailHmac())).isFalse();
  }

  @Test
  void subkeysDoNotPrintBytes() {
    assertThat(SignerSubkeys.derive(randomKey()).toString()).isEqualTo("SignerSubkeys[redacted]");
    assertThat(new InMemoryKms().toString()).isEqualTo("InMemoryKms[redacted]");
    assertThat(new InMemoryKms().generateDataKey(1).toString()).isEqualTo("DataKey[redacted]");
  }

  @Test
  void wrapAndUnwrapRoundTripOnlyWithTheSameAad() {
    SecretKey kek = Aead.key(randomKey());
    byte[] signerKey = randomKey();
    UUID keyRef = UUID.randomUUID();
    UUID accountId = UUID.randomUUID();

    byte[] wrapped = Aead.encrypt(kek, signerKey, Keystore.aad(keyRef, accountId));
    assertThat(wrapped).hasSize(12 + 32 + 16);
    assertThat(
            Arrays.equals(Aead.decrypt(kek, wrapped, Keystore.aad(keyRef, accountId)), signerKey))
        .isTrue();

    assertThatThrownBy(() -> Aead.decrypt(kek, wrapped, Keystore.aad(UUID.randomUUID(), accountId)))
        .isInstanceOf(Aead.AeadFailureException.class);
    assertThatThrownBy(() -> Aead.decrypt(kek, wrapped, Keystore.aad(keyRef, UUID.randomUUID())))
        .isInstanceOf(Aead.AeadFailureException.class);
    // key_ref e conta trocados de lugar também não conferem
    assertThatThrownBy(() -> Aead.decrypt(kek, wrapped, Keystore.aad(accountId, keyRef)))
        .isInstanceOf(Aead.AeadFailureException.class);
    assertThatThrownBy(
            () -> Aead.decrypt(Aead.key(randomKey()), wrapped, Keystore.aad(keyRef, accountId)))
        .isInstanceOf(Aead.AeadFailureException.class);
  }

  @Test
  void kmsUnwrapsOnlyTheDataKeyOfTheSameVersionWithTheSameMasterKey() {
    InMemoryKms kms = new InMemoryKms();
    InMemoryKms.DataKey dataKey = kms.generateDataKey(1);

    assertThat(Arrays.equals(kms.decryptDataKey(1, dataKey.wrapped()), dataKey.plaintext()))
        .isTrue();
    assertThat(kms.decryptCalls()).isEqualTo(1);
    assertThatThrownBy(() -> kms.decryptDataKey(2, dataKey.wrapped()))
        .isInstanceOf(Aead.AeadFailureException.class);
    // Outra execução tem outra chave mestra
    assertThatThrownBy(() -> new InMemoryKms().decryptDataKey(1, dataKey.wrapped()))
        .isInstanceOf(Aead.AeadFailureException.class);
  }
}
