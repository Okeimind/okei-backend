package io.github.okeimind.sealing.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** O pedido tem seis campos e 67 bytes; tudo o que foge disso é recusado sem repetir o conteúdo. */
class SignRequestCodecTest {

  private static final UUID DOCUMENT = UUID.fromString("01941f29-7c00-7000-8000-00000000000a");
  private static final UUID JOB = UUID.fromString("01941f29-7c00-7000-8000-00000000000b");
  private static final byte[] DIGEST =
      HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");

  /** Layout por literal: versão, algoritmo, ambiente, documento, job e digest. */
  private static final String PRODUCTION_REQUEST =
      "01"
          + "01"
          + "01"
          + "01941f297c007000800000000000000a"
          + "01941f297c007000800000000000000b"
          + "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";

  private static byte[] validMessage() {
    return HexFormat.of().parseHex(PRODUCTION_REQUEST);
  }

  private static byte[] withByte(int offset, int value) {
    byte[] message = validMessage();
    message[offset] = (byte) value;
    return message;
  }

  private static void assertRefused(byte[] message, ProtocolException.Reason reason, String text) {
    assertThatThrownBy(() -> SignRequestCodec.decode(message))
        .isInstanceOfSatisfying(
            ProtocolException.class, e -> assertThat(e.reason()).isEqualTo(reason))
        .hasMessage(text)
        .hasNoCause();
  }

  @Test
  void layoutIsFixed() {
    SignRequest request =
        SignRequest.of(
            SealAlgorithm.RSA_PKCS1_SHA256, SealEnvironment.PRODUCTION, DOCUMENT, JOB, DIGEST);

    byte[] encoded = SignRequestCodec.encode(request);

    assertThat(encoded).hasSize(67).isEqualTo(validMessage());
    assertThat(SignRequestCodec.LENGTH).isEqualTo(67);
    assertThat(SignRequestCodec.decode(encoded)).isEqualTo(request);
  }

  @Test
  void sandboxHasItsOwnEnvironmentByte() {
    SignRequest request = SignRequestCodec.decode(withByte(2, 0));

    assertThat(request.environment()).isEqualTo(SealEnvironment.SANDBOX);
    assertThat(SignRequestCodec.encode(request)).isEqualTo(withByte(2, 0));
  }

  @Test
  void requestHasTheseSixFieldsAndNoOther() {
    assertThat(Arrays.stream(SignRequest.class.getRecordComponents()).map(RecordComponent::getName))
        .containsExactly("version", "algorithm", "environment", "documentId", "jobId", "digest");
    assertThat(
            Arrays.stream(SignRequest.class.getRecordComponents())
                .map(component -> component.getType().getSimpleName()))
        .containsExactly("byte", "SealAlgorithm", "SealEnvironment", "UUID", "UUID", "byte[]");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 66, 68, 134})
  void anotherLengthIsRefused(int length) {
    assertRefused(
        Arrays.copyOf(validMessage(), length),
        ProtocolException.Reason.WRONG_LENGTH,
        "message does not have the fixed length");
  }

  @Test
  void pdfOfOneMebibyteIsRefusedWithoutEcho() {
    byte[] pdf = new byte[1 << 20];
    byte[] header = "%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(header, 0, pdf, 0, header.length);

    assertRefused(
        pdf, ProtocolException.Reason.WRONG_LENGTH, "message does not have the fixed length");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2, 3, 0x25, 0x7F, 0x80, 0xFF})
  void anotherVersionIsRefused(int version) {
    assertRefused(
        withByte(0, version), ProtocolException.Reason.UNKNOWN_VERSION, "unknown protocol version");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2, 3, 0x7F, 0x80, 0xFF})
  void anotherAlgorithmIsRefused(int algorithm) {
    assertRefused(
        withByte(1, algorithm), ProtocolException.Reason.UNKNOWN_ALGORITHM, "unknown algorithm");
  }

  @ParameterizedTest
  @ValueSource(ints = {2, 3, 0x7F, 0x80, 0xFF})
  void anotherEnvironmentIsRefused(int environment) {
    assertRefused(
        withByte(2, environment),
        ProtocolException.Reason.UNKNOWN_ENVIRONMENT,
        "unknown environment");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 31, 33, 64})
  void requestIsNotBuiltWithADigestOfAnotherLength(int length) {
    assertThatThrownBy(() ->
            SignRequest.of(
                SealAlgorithm.RSA_PKCS1_SHA256,
                SealEnvironment.SANDBOX,
                DOCUMENT,
                JOB,
                new byte[length]))
        .isInstanceOf(ProtocolException.class);
  }

  @Test
  void requestKeepsItsOwnCopyOfTheDigestAndDoesNotShowIt() {
    byte[] digest = DIGEST.clone();
    SignRequest request =
        SignRequest.of(
            SealAlgorithm.RSA_PKCS1_SHA256, SealEnvironment.SANDBOX, DOCUMENT, JOB, digest);

    digest[0] = 0x55;
    request.digest()[1] = 0x55;

    assertThat(request.digest()).isEqualTo(DIGEST);
    assertThat(request.toString())
        .isEqualTo(
            "SignRequest[environment=sandbox, documentId=" + DOCUMENT + ", jobId=" + JOB + "]");
  }

  @Test
  void theFixedListsHaveOnlyTheseValues() {
    assertThat(SealAlgorithm.values()).hasSize(1);
    assertThat(SealAlgorithm.RSA_PKCS1_SHA256.digestLength()).isEqualTo(32);
    assertThat(Arrays.stream(SealEnvironment.values()).map(SealEnvironment::id))
        .containsExactlyInAnyOrder("production", "sandbox");
  }
}
