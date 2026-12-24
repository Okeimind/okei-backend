package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.signer.SignatureLogEntry;
import io.github.okeimind.shared.Jcs;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * O assinante escreve o registro sem biblioteca; os bytes precisam ser os da {@link Jcs}, que é
 * quem lê e confere esses objetos deste lado.
 */
class SignerLogJcsParityTest {

  private static final String LOW_ID = "00000000-0000-0000-0000-000000000000";
  private static final String HIGH_ID = "ffffffff-ffff-ffff-ffff-ffffffffffff";

  static Stream<SignatureLogEntry> entries() {
    List<String> instants =
        List.of(
            "2026-12-24T12:00:00Z",
            "2026-12-24T12:00:00.500Z",
            "2026-12-24T23:59:59.999999Z",
            "2026-12-24T23:59:59.999999999Z");
    // Serial de um byte e de vinte, o menor e o maior aceitos.
    List<String> serials = List.of("00", "7f", "0123456789abcdef", "ff".repeat(20));
    return instants.stream()
        .flatMap(instant ->
            serials.stream()
                .flatMap(serial ->
                    Stream.of(
                        entry(serial, "0".repeat(64), LOW_ID, "production", instant),
                        entry(serial, "0123456789abcdef".repeat(4), HIGH_ID, "sandbox", instant),
                        entry(serial, "f".repeat(64), HIGH_ID, "production", instant))));
  }

  private static SignatureLogEntry entry(
      String serial, String hash, String id, String environment, String instant) {
    return new SignatureLogEntry(
        "RSA_PKCS1_SHA256", serial, hash, hash, id, environment, id, instant, id);
  }

  @ParameterizedTest
  @MethodSource("entries")
  void bytesEqualTheOnesOfThePlatformJcs(SignatureLogEntry entry) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("version", "1");
    fields.put("request_id", entry.requestId());
    fields.put("received_at", entry.receivedAt());
    fields.put("job_id", entry.jobId());
    fields.put("environment", entry.environment());
    fields.put("document_id", entry.documentId());
    fields.put("digest", entry.digest());
    fields.put("certificate_sha256", entry.certificateSha256());
    fields.put("certificate_serial", entry.certificateSerial());
    fields.put("algorithm", entry.algorithm());

    assertThat(entry.canonicalBytes()).isEqualTo(Jcs.canonicalize(fields));
  }
}
