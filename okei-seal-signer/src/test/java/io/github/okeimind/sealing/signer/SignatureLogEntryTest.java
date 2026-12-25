package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealAlgorithm;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Campos, texto canônico e alfabeto do objeto do registro, fixos por literal. */
class SignatureLogEntryTest {

  private static final String DIGEST =
      "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
  private static final String CERTIFICATE_SHA256 =
      "f0e1d2c3b4a5968778695a4b3c2d1e0ff0e1d2c3b4a5968778695a4b3c2d1e0f";
  private static final String DOCUMENT = "01941f29-7c00-7000-8000-00000000000a";
  private static final String JOB = "01941f29-7c00-7000-8000-00000000000b";
  private static final String REQUEST = "01941f29-7c00-7000-8000-00000000000c";

  private static SignatureLogEntry entryAt(Instant receivedAt) {
    return SignatureLogEntry.of(
        SealEnvironment.PRODUCTION,
        receivedAt,
        UUID.fromString(REQUEST),
        new CertificateId("0a1b2c", CERTIFICATE_SHA256),
        SignRequest.of(
            SealAlgorithm.RSA_PKCS1_SHA256,
            SealEnvironment.PRODUCTION,
            UUID.fromString(DOCUMENT),
            UUID.fromString(JOB),
            HexFormat.of().parseHex(DIGEST)));
  }

  @ParameterizedTest
  @CsvSource({
    "2026-12-24T12:00:00Z, 2026-12-24T12:00:00Z",
    "2026-12-24T12:00:00.500Z, 2026-12-24T12:00:00.500Z",
    "2026-12-24T12:00:00.123456Z, 2026-12-24T12:00:00.123456Z",
    "2026-12-24T12:00:00.123456789Z, 2026-12-24T12:00:00.123456789Z"
  })
  void canonicalTextOfAFixedRequest(Instant receivedAt, String written) {
    assertThat(new String(entryAt(receivedAt).canonicalBytes(), StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"algorithm\":\"RSA_PKCS1_SHA256\","
                + "\"certificate_serial\":\"0a1b2c\","
                + "\"certificate_sha256\":\""
                + CERTIFICATE_SHA256
                + "\",\"digest\":\""
                + DIGEST
                + "\",\"document_id\":\""
                + DOCUMENT
                + "\",\"environment\":\"production\","
                + "\"job_id\":\""
                + JOB
                + "\",\"received_at\":\""
                + written
                + "\",\"request_id\":\""
                + REQUEST
                + "\",\"version\":\"1\"}");
  }

  @Test
  void entryHasTheseFieldsAndNoOther() {
    assertThat(
            Arrays.stream(SignatureLogEntry.class.getRecordComponents())
                .map(RecordComponent::getName))
        .containsExactly(
            "algorithm",
            "certificateSerial",
            "certificateSha256",
            "digest",
            "documentId",
            "environment",
            "jobId",
            "receivedAt",
            "requestId");
  }

  private static final List<String> VALID =
      List.of(
          "RSA_PKCS1_SHA256",
          "0a1b2c",
          CERTIFICATE_SHA256,
          DIGEST,
          DOCUMENT,
          "production",
          JOB,
          "2026-12-24T12:00:00.500Z",
          REQUEST);

  private static SignatureLogEntry entry(List<String> values) {
    return new SignatureLogEntry(
        values.get(0),
        values.get(1),
        values.get(2),
        values.get(3),
        values.get(4),
        values.get(5),
        values.get(6),
        values.get(7),
        values.get(8));
  }

  private static SignatureLogEntry with(int field, String value) {
    List<String> values = new ArrayList<>(VALID);
    values.set(field, value);
    return entry(values);
  }

  private static boolean accepted(int field, String value) {
    try {
      with(field, value);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * Alfabeto de cada campo por literal: num valor válido, a primeira posição recebe todo caractere
   * até U+06FF, que inclui os dígitos arábicos, e as outras, todo Latin-1. O conjunto dos aceitos
   * precisa ser este. Os dígitos de largura total ficam no teste seguinte.
   */
  @ParameterizedTest(name = "{1}")
  @CsvSource({
    "0, algorithm, 1256ACHKPRS_",
    "1, certificate_serial, 0123456789abcdef",
    "2, certificate_sha256, 0123456789abcdef",
    "3, digest, 0123456789abcdef",
    "4, document_id, -0123456789abcdef",
    "5, environment, cdinoprtu",
    "6, job_id, -0123456789abcdef",
    "7, received_at, -.0123456789:TZ",
    "8, request_id, -0123456789abcdef"
  })
  void acceptedCharactersOfEachField(int field, String name, String alphabet) {
    String valid = VALID.get(field);
    TreeSet<Character> accepted = new TreeSet<>();
    for (int position = 0; position < valid.length(); position++) {
      int last = position == 0 ? 0x06FF : 0xFF;
      for (int c = 0; c <= last; c++) {
        String changed = valid.substring(0, position) + (char) c + valid.substring(position + 1);
        if (accepted(field, changed)) {
          accepted.add((char) c);
        }
      }
    }
    assertThat(accepted)
        .containsExactlyElementsOf(alphabet.chars().mapToObj(c -> (char) c).toList());
  }

  static List<Integer> fields() {
    return List.of(0, 1, 2, 3, 4, 5, 6, 7, 8);
  }

  @ParameterizedTest
  @MethodSource("fields")
  void emptyLongerAndEscapedValuesAreRefusedWithoutEcho(int field) {
    String valid = VALID.get(field);
    for (String bad :
        List.of(
            "",
            valid + "\"",
            valid + "\\",
            valid + "\n",
            "\"" + valid,
            valid + "\u0000",
            "\uFF11" + valid.substring(1),
            valid.repeat(8),
            valid.toLowerCase() + valid.toUpperCase())) {
      assertThatThrownBy(() -> with(field, bad))
          .isInstanceOf(IllegalArgumentException.class)
          .message()
          .endsWith("is outside its alphabet or format")
          .doesNotContain("\"", "\\", "\n");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "0a1", "0A", "0x0a", "000102030405060708090a0b0c0d0e0f1011121314"})
  void serialHasWholeBytesUpToTwenty(String serial) {
    assertThat(accepted(1, serial)).isFalse();
  }

  @Test
  void serialAcceptsOneAndTwentyBytes() {
    assertThat(accepted(1, "0a")).isTrue();
    assertThat(accepted(1, "000102030405060708090a0b0c0d0e0f10111213")).isTrue();
  }
}
