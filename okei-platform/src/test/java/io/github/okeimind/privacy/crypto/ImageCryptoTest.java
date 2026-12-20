package io.github.okeimind.privacy.crypto;

import static io.github.okeimind.privacy.crypto.FieldCryptoTest.assertAuthenticationFailure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.privacy.KeyEnvironment;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Cifra de imagem: AAD v1 com uso de imagem, {@code evidence} e {@code storage_key} em vetor
 * literal, subchave de imagem conferida por fora do serviço, ida e volta de 8 MiB, limites antes de
 * buscar a chave e separação entre campo e imagem e entre evidências.
 */
class ImageCryptoTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final UUID ORGANIZATION = UUID.fromString("01020304-0506-0708-090a-0b0c0d0e0f10");
  private static final UUID ACCOUNT = UUID.fromString("11121314-1516-1718-191a-1b1c1d1e1f20");
  private static final UUID KEY_REF = UUID.fromString("21222324-2526-2728-292a-2b2c2d2e2f30");
  private static final UUID EVIDENCE = UUID.fromString("31323334-3536-3738-393a-3b3c3d3e3f40");

  /** AAD v1 esperada para a imagem do vínculo fixo, escrita à mão. */
  private static final String EXPECTED_AAD =
      "01" // versão
          + "02" // uso: imagem
          + "02" // ambiente: sandbox
          + "0102030405060708090a0b0c0d0e0f10"
          + "1112131415161718191a1b1c1d1e1f20"
          + "2122232425262728292a2b2c2d2e2f30"
          + "3132333435363738393a3b3c3d3e3f40"
          + "08" // tamanho da tabela
          + "65766964656e6365" // evidence
          + "0b" // tamanho da coluna
          + "73746f726167655f6b6579"; // storage_key

  private final CryptoFixture fixture = new CryptoFixture();
  private final ImageCrypto service = fixture.image();

  private ImageBinding binding(UUID keyRef) {
    return new ImageBinding(
        KeyEnvironment.PRODUCTION, UUID.randomUUID(), UUID.randomUUID(), keyRef, UUID.randomUUID());
  }

  private UUID key() {
    return fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
  }

  @Test
  void aadOfAFixedImageBindingIsTheLiteralVector() {
    ImageBinding fixed =
        new ImageBinding(KeyEnvironment.SANDBOX, ORGANIZATION, ACCOUNT, KEY_REF, EVIDENCE);

    assertThat(HEX.formatHex(fixed.aad())).isEqualTo(EXPECTED_AAD);
  }

  @Test
  void imageOpensByHandOnlyWithTheImageSubkey() throws Exception {
    byte[] signerKey = CryptoFixture.random(32);
    UUID keyRef = fixture.knownKey(signerKey, ACCOUNT, KeyEnvironment.SANDBOX);
    ImageBinding binding =
        new ImageBinding(KeyEnvironment.SANDBOX, ORGANIZATION, ACCOUNT, keyRef, EVIDENCE);
    byte[] image = CryptoFixture.random(1000);
    byte[] aad =
        HEX.parseHex(
            EXPECTED_AAD.replace(
                "2122232425262728292a2b2c2d2e2f30", keyRef.toString().replace("-", "")));

    byte[] sealed = service.encrypt(binding, image);

    assertThat(sealed).hasSize(image.length + 29);
    assertThat(sealed[0]).isEqualTo((byte) 0x01);
    assertThat(
            CryptoFixture.openByHand(CryptoFixture.subkey(signerKey, "image-enc-v1"), aad, sealed))
        .isEqualTo(image);
    for (String other : List.of("field-enc-v1", "trail-hmac-v1")) {
      assertThatThrownBy(
              () -> CryptoFixture.openByHand(CryptoFixture.subkey(signerKey, other), aad, sealed))
          .as(other)
          .isInstanceOf(GeneralSecurityException.class);
    }
  }

  @Test
  void eightMebibyteFileGeneratedByCodeMakesTheRoundTrip() {
    ImageBinding binding = binding(key());
    byte[] image = CryptoFixture.random(8 * 1024 * 1024);

    byte[] sealed = service.encrypt(binding, image);

    assertThat(sealed).hasSize(image.length + 29);
    assertThat(service.decrypt(binding, sealed)).isEqualTo(image);
    assertThat(CryptoFixture.indexOf(sealed, java.util.Arrays.copyOf(image, 64))).isEqualTo(-1);
  }

  @Test
  void emptyAndOversizedImagesAreRefusedBeforeTouchingTheKey() {
    ImageBinding missingKey = binding(UUID.randomUUID());

    assertThatThrownBy(() -> service.encrypt(missingKey, new byte[0]))
        .isInstanceOfSatisfying(
            CryptoInputRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(CryptoInputRejectedException.Reason.EMPTY));
    assertThatThrownBy(
            () -> service.encrypt(missingKey, new byte[ImageCrypto.DEFAULT_MAX_BYTES + 1]))
        .isInstanceOfSatisfying(
            CryptoInputRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(CryptoInputRejectedException.Reason.TOO_LARGE));
    assertThat(fixture.derived).isEmpty();
  }

  @Test
  void imageAtTheDefaultLimitIsAcceptedAndTheLimitIsConfigurable() {
    ImageBinding binding = binding(key());
    byte[] atLimit = new byte[ImageCrypto.DEFAULT_MAX_BYTES];
    atLimit[0] = 1;
    ImageCrypto small = new ImageCrypto(fixture.lease(), 256);

    assertThat(service.decrypt(binding, service.encrypt(binding, atLimit))).isEqualTo(atLimit);
    assertThat(small.decrypt(binding, small.encrypt(binding, new byte[256]))).hasSize(256);
    assertThatThrownBy(() -> small.encrypt(binding, new byte[257]))
        .isInstanceOf(CryptoInputRejectedException.class);
  }

  @Test
  void imageDoesNotOpenAsAFieldOfTheSameEvidenceRow() {
    UUID account = UUID.randomUUID();
    UUID organization = UUID.randomUUID();
    UUID keyRef = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID evidence = UUID.randomUUID();
    ImageBinding image =
        new ImageBinding(KeyEnvironment.PRODUCTION, organization, account, keyRef, evidence);
    FieldBinding field =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            organization,
            account,
            keyRef,
            ImageBinding.TABLE,
            ImageBinding.COLUMN,
            evidence);
    byte[] sealed = service.encrypt(image, "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    assertAuthenticationFailure(() -> fixture.field().decrypt(field, sealed), sealed);
    assertThat(service.decrypt(image, sealed)).containsExactly('a', 'b', 'c');
  }

  @Test
  void imageOfOneEvidenceDoesNotOpenWithTheIdOfAnother() {
    ImageBinding binding = binding(key());
    ImageBinding otherEvidence =
        new ImageBinding(
            binding.environment(),
            binding.organizationId(),
            binding.accountId(),
            binding.keyRef(),
            UUID.randomUUID());
    byte[] sealed = service.encrypt(binding, CryptoFixture.random(512));

    assertAuthenticationFailure(() -> service.decrypt(otherEvidence, sealed), sealed);
  }

  @Test
  void tamperedImageFailsAndUnknownVersionIsAFormatFailure() {
    ImageBinding binding = binding(key());
    byte[] sealed = service.encrypt(binding, CryptoFixture.random(64));
    byte[] flipped = sealed.clone();
    flipped[20] ^= 1;
    byte[] version = sealed.clone();
    version[0] = 0x00;

    assertAuthenticationFailure(() -> service.decrypt(binding, flipped), sealed);
    assertAuthenticationFailure(() -> service.decrypt(binding, new byte[0]), sealed);
    assertThatThrownBy(() -> service.decrypt(binding, version))
        .isInstanceOf(CiphertextFormatException.class);
  }

  @Test
  void subkeyIsZeroedAndDestroyedKeyFails() {
    UUID keyRef = key();
    ImageBinding binding = binding(keyRef);
    byte[] sealed = service.encrypt(binding, CryptoFixture.random(64));
    service.decrypt(binding, sealed);
    fixture.destroy(keyRef);

    assertThat(fixture.derived).hasSize(2).allSatisfy(k -> assertThat(k).containsOnly((byte) 0));
    assertThatThrownBy(() -> service.decrypt(binding, sealed))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThatThrownBy(() -> service.encrypt(binding, CryptoFixture.random(8)))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }
}
