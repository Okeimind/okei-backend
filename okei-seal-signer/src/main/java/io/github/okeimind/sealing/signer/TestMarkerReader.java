package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.TestCertificateMarker;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Optional;

/** Lê num certificado a marca de AC de teste ({@link TestCertificateMarker}). */
final class TestMarkerReader {

  private static final byte OCTET_STRING = 0x04;
  private static final byte UTF8_STRING = 0x0C;

  private TestMarkerReader() {}

  /** Indica se o certificado tem a extensão, com qualquer valor. */
  static boolean isMarked(X509Certificate certificate) {
    return certificate.getExtensionValue(TestCertificateMarker.OID) != null;
  }

  /**
   * AC de teste que emitiu. Vazio sem a extensão e com valor ausente, malformado ou fora da lista.
   * A comparação é com os bytes esperados de cada origem; nada do certificado é interpretado.
   */
  static Optional<TestCertificateMarker.Origin> origin(X509Certificate certificate) {
    byte[] encoded = certificate.getExtensionValue(TestCertificateMarker.OID);
    return Arrays.stream(TestCertificateMarker.Origin.values())
        .filter(origin -> Arrays.equals(encoded, expected(origin)))
        .findFirst();
  }

  /** {@code OCTET STRING { UTF8String id }}; os ids têm menos de 126 bytes. */
  private static byte[] expected(TestCertificateMarker.Origin origin) {
    byte[] id = origin.id().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(4 + id.length)
        .put(OCTET_STRING)
        .put((byte) (2 + id.length))
        .put(UTF8_STRING)
        .put((byte) id.length)
        .put(id)
        .array();
  }
}
