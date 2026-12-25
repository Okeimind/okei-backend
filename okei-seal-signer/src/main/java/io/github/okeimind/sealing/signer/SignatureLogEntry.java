package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealAlgorithm;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Objeto do registro de um pedido, gravado antes da assinatura.
 *
 * <p>A forma gravada é JSON canônico (RFC 8785). Todos os campos são texto, sem número nem
 * caractere que peça escape, e nesse recorte a forma canônica é ordenar os nomes e escrever sem
 * espaço. Por isso o construtor recusa todo valor fora do formato do campo: a escrita não escapa
 * nada.
 *
 * @param algorithm nome do algoritmo do pedido
 * @param certificateSerial serial do certificado usado, em hexadecimal
 * @param certificateSha256 SHA-256 do certificado usado, em hexadecimal
 * @param digest digest recebido, em hexadecimal
 * @param documentId id enviado pelo {@code seal}, só como dado
 * @param environment ambiente da instância
 * @param jobId id enviado pelo {@code seal}, só como dado
 * @param receivedAt instante do recebimento, em UTC
 * @param requestId id do pedido, gerado pelo assinante
 */
public record SignatureLogEntry(
    String algorithm,
    String certificateSerial,
    String certificateSha256,
    String digest,
    String documentId,
    String environment,
    String jobId,
    String receivedAt,
    String requestId) {

  /** Versão do formato, gravada como texto. */
  static final String VERSION = "1";

  private static final Pattern ALGORITHM = Pattern.compile("RSA_PKCS1_SHA256");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern ID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
  private static final Pattern ENVIRONMENT = Pattern.compile("production|sandbox");
  private static final Pattern INSTANT =
      Pattern.compile(
          "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.(?:[0-9]{3}){1,3})?Z");

  public SignatureLogEntry {
    require(ALGORITHM, algorithm, "algorithm");
    require(CertificateId.SERIAL, certificateSerial, "certificate_serial");
    require(SHA256, certificateSha256, "certificate_sha256");
    require(SHA256, digest, "digest");
    require(ID, documentId, "document_id");
    require(ENVIRONMENT, environment, "environment");
    require(ID, jobId, "job_id");
    require(INSTANT, receivedAt, "received_at");
    require(ID, requestId, "request_id");
  }

  static SignatureLogEntry of(
      SealEnvironment environment,
      Instant receivedAt,
      UUID requestId,
      CertificateId certificate,
      SignRequest request) {
    return new SignatureLogEntry(
        name(request.algorithm()),
        certificate.serial(),
        certificate.sha256(),
        HexFormat.of().formatHex(request.digest()),
        request.documentId().toString(),
        environment.id(),
        request.jobId().toString(),
        receivedAt.toString(),
        requestId.toString());
  }

  private static String name(SealAlgorithm algorithm) {
    return switch (algorithm) {
      case RSA_PKCS1_SHA256 -> "RSA_PKCS1_SHA256";
    };
  }

  /** Forma gravada: JSON canônico em UTF-8. */
  public byte[] canonicalBytes() {
    // TreeMap de String compara unidades UTF-16, a ordem que a RFC 8785 pede.
    Map<String, String> fields =
        new TreeMap<>(
            Map.of(
                "algorithm", algorithm,
                "certificate_serial", certificateSerial,
                "certificate_sha256", certificateSha256,
                "digest", digest,
                "document_id", documentId,
                "environment", environment,
                "job_id", jobId,
                "received_at", receivedAt,
                "request_id", requestId,
                "version", VERSION));
    StringBuilder json = new StringBuilder("{");
    fields.forEach((name, value) -> {
      if (json.length() > 1) {
        json.append(',');
      }
      json.append('"').append(name).append("\":\"").append(value).append('"');
    });
    return json.append('}').toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void require(Pattern pattern, String value, String field) {
    if (!pattern.matcher(value).matches()) {
      throw new IllegalArgumentException(field + " is outside its alphabet or format");
    }
  }
}
