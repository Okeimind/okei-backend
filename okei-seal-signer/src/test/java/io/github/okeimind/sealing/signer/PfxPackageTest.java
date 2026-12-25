package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.okeimind.devtools.SealCertificateCase;
import io.github.okeimind.devtools.SealCertificateCases;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Formato do pacote do PFX: o que abre, o que não abre e o que a recusa deixa ver. */
class PfxPackageTest {

  private static final Clock CLOCK = Clock.fixed(SignerRig.NOW, ZoneOffset.UTC);

  private static SealMaterial material;

  @BeforeAll
  static void build() {
    material = SealMaterial.of(SealEnvironment.PRODUCTION, SignerRig.devtoolsSeal());
  }

  private static SealKey open(byte[] content, SealEnvironment environment, String serial) {
    return PfxPackage.open(content, environment, serial, material.kms(), SealKey::fromPkcs12);
  }

  private static SealKey open(byte[] content) {
    return open(content, SealEnvironment.PRODUCTION, material.issued().serial());
  }

  private static void assertRefusedWithoutValues(Runnable opening) {
    Throwable refusal = catchThrowable(opening::run);

    assertThat(refusal).isInstanceOf(StartupRefusedException.class).hasNoCause();
    assertThat(refusal.getSuppressed()).isEmpty();
    HexFormat hex = HexFormat.of();
    assertThat(refusal.getMessage())
        .doesNotContain(new String(material.password()))
        .doesNotContain(hex.formatHex(material.kms().clearDataKey))
        .doesNotContain(material.issued().serial())
        .hasSizeLessThan(160);
  }

  private static int wrappedLength() {
    return Short.toUnsignedInt(ByteBuffer.wrap(material.content()).getShort(1));
  }

  @Test
  void packageOpensForItsEnvironmentAndSerial() {
    SealKey key = open(material.content());

    assertThat(key.chain()).isEqualTo(material.issued().chain());
    assertThat(key.certificate().serial()).isEqualTo(material.issued().serial());
  }

  @Test
  void layoutIsFixedByVersionAndRegions() {
    byte[] content = material.content();

    assertThat(content[0]).isEqualTo((byte) 1);
    // KMS do teste: nonce de 12, chave de 32 e tag de 16.
    assertThat(wrappedLength()).isEqualTo(60);
    int plaintext = 4 + material.pkcs12().length + material.password().length;
    assertThat(content).hasSize(3 + 60 + 12 + plaintext + 16);
    open(content);
    assertThat(new String(material.kms().lastContext, StandardCharsets.US_ASCII))
        .isEqualTo("production:" + material.issued().serial());
  }

  @Test
  void nothingInClearInsideThePackage() {
    assertThat(indexOf(material.content(), Arrays.copyOf(material.pkcs12(), 64))).isNegative();
    assertThat(
            indexOf(
                material.content(),
                new String(material.password()).getBytes(StandardCharsets.UTF_8)))
        .isNegative();
    assertThat(indexOf(material.content(), material.kms().clearDataKey)).isNegative();
  }

  @Test
  void eachPackageHasANewDataKey() {
    byte[] first = material.kms().clearDataKey;
    byte[] again =
        PfxPackage.build(
            SealEnvironment.PRODUCTION,
            material.pkcs12(),
            material.password(),
            material.kms(),
            CLOCK);

    assertThat(material.kms().clearDataKey).isNotEqualTo(first);
    assertThat(again).isNotEqualTo(material.content());
    assertThatCode(() -> open(again)).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2, 3, 0xFF})
  void anotherVersionIsRefused(int version) {
    byte[] content = material.content().clone();
    content[0] = (byte) version;

    assertRefusedWithoutValues(() -> open(content));
    assertThat(catchThrowable(() -> open(content))).hasMessageContaining("version");
  }

  static Stream<Arguments> flippedRegions() {
    byte[] content = material.content();
    int nonce = 3 + wrappedLength();
    return Stream.of(
        Arguments.of("versão", 0),
        Arguments.of("tamanho da chave embrulhada, byte alto", 1),
        Arguments.of("tamanho da chave embrulhada, byte baixo", 2),
        Arguments.of("chave embrulhada, primeiro byte", 3),
        Arguments.of("chave embrulhada, meio", 3 + wrappedLength() / 2),
        Arguments.of("chave embrulhada, último byte", nonce - 1),
        Arguments.of("nonce", nonce),
        Arguments.of("cifrado, tamanho do PKCS#12", nonce + 12),
        Arguments.of("cifrado, PKCS#12", nonce + 12 + 100),
        Arguments.of("cifrado, senha", content.length - 17),
        Arguments.of("tag, primeiro byte", content.length - 16),
        Arguments.of("tag, último byte", content.length - 1));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("flippedRegions")
  void oneByteChangedInAnyRegionIsRefused(String region, int offset) {
    byte[] content = material.content().clone();
    content[offset] ^= 0x01;

    assertRefusedWithoutValues(() -> open(content));
  }

  static IntStream truncations() {
    int length = material.content().length;
    int nonce = 3 + wrappedLength();
    return IntStream.of(
        0,
        1,
        2,
        3,
        4,
        nonce - 1,
        nonce,
        nonce + 12,
        nonce + 28,
        length / 2,
        length - 16,
        length - 1);
  }

  @ParameterizedTest
  @MethodSource("truncations")
  void truncatedPackageIsRefused(int length) {
    byte[] content = Arrays.copyOf(material.content(), length);

    assertRefusedWithoutValues(() -> open(content));
  }

  @Test
  void leftoverBytesAndAnOversizedPackageAreRefused() {
    byte[] longer = Arrays.copyOf(material.content(), material.content().length + 1);
    assertRefusedWithoutValues(() -> open(longer));
    assertRefusedWithoutValues(() -> open(Arrays.copyOf(material.content(), (1 << 20) + 1)));
  }

  /** O KMS do teste não confere o contexto: a AAD do pacote é a única defesa aqui. */
  @Test
  void packageOfAnotherEnvironmentOrSerialIsRefusedByTheAdditionalData() {
    assertRefusedWithoutValues(
        () -> open(material.content(), SealEnvironment.SANDBOX, material.issued().serial()));

    String serial = material.issued().serial();
    String other = (serial.startsWith("40") ? "41" : "40") + serial.substring(2);
    assertRefusedWithoutValues(() -> open(material.content(), SealEnvironment.PRODUCTION, other));
  }

  @Test
  void packageIsNotBuiltFromAnUnusablePkcs12() {
    Throwable wrongPassword =
        catchThrowable(() ->
            PfxPackage.build(
                SealEnvironment.PRODUCTION,
                material.pkcs12(),
                TestCa.newPassword(),
                material.kms(),
                CLOCK));

    assertThat(wrongPassword).isInstanceOf(IllegalArgumentException.class).hasNoCause();
  }

  @Test
  void packageIsNotBuiltWithTheCertificateOfAnotherKey() {
    TestCa.Issued other = SignerRig.seal(TestCa.Marker.of("okei-devtools"));
    char[] password = TestCa.newPassword();
    byte[] mismatched = new TestCa.Issued(other.keys(), material.issued().chain()).pkcs12(password);

    assertThat(
            catchThrowable(() ->
                PfxPackage.build(
                    SealEnvironment.PRODUCTION, mismatched, password, material.kms(), CLOCK)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
    assertThat(catchThrowable(() -> SealKey.fromPkcs12(mismatched, 0, mismatched.length, password)))
        .hasMessage("the certificate does not belong to the key");
  }

  static List<SealCertificateCase> sealCertificates() {
    return SealCertificateCases.at(SignerRig.NOW);
  }

  /** A mesma tabela da subida: um certificado recusado nem vira pacote. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("sealCertificates")
  void onlyAnAcceptedSealCertificateIsPackaged(SealCertificateCase item) {
    char[] password = TestCa.newPassword();
    byte[] pkcs12 = SignerRig.issued(item).pkcs12(password);

    for (SealEnvironment environment : SealEnvironment.values()) {
      Throwable refusal =
          catchThrowable(
              () -> PfxPackage.build(environment, pkcs12, password, material.kms(), CLOCK));
      boolean accepted =
          environment == SealEnvironment.PRODUCTION
              ? item.acceptedInProduction()
              : item.acceptedOutsideProduction();
      if (accepted) {
        assertThat(refusal).as(environment.id()).isNull();
      } else {
        assertThat(refusal)
            .as(environment.id())
            .isInstanceOf(IllegalArgumentException.class)
            .hasNoCause();
      }
    }
  }

  @Test
  void passwordOutsideAsciiSurvivesTheRoundTrip() {
    char[] password = ("sênha-€-" + new String(TestCa.newPassword())).toCharArray();
    byte[] content =
        PfxPackage.build(
            SealEnvironment.SANDBOX,
            material.issued().pkcs12(password),
            password,
            material.kms(),
            CLOCK);

    assertThatCode(() -> open(content, SealEnvironment.SANDBOX, material.issued().serial()))
        .doesNotThrowAnyException();
  }

  static int indexOf(byte[] haystack, byte[] needle) {
    return IntStream.rangeClosed(0, haystack.length - needle.length)
        .filter(start ->
            Arrays.equals(haystack, start, start + needle.length, needle, 0, needle.length))
        .findFirst()
        .orElse(-1);
  }
}
