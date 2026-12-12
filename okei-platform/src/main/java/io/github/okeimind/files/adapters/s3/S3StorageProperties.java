package io.github.okeimind.files.adapters.s3;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração do adaptador S3 ({@code okei.storage.s3.*}). Endpoint, região e bucket vêm da rota
 * em {@code storage_location}; daqui vêm as credenciais e o comportamento do cliente.
 *
 * @param accessKey chave de acesso do provedor
 * @param secretKey segredo da chave de acesso
 * @param pathStyleAccess endereça o bucket no caminho da URL ({@code endpoint/bucket/chave}) em vez
 *     do nome do host; o SeaweedFS local usa o caminho
 * @param presignedPutTtl prazo da URL pré-assinada de PUT, de um segundo a sete dias (limite da
 *     assinatura SigV4)
 */
@ConfigurationProperties("okei.storage.s3")
public record S3StorageProperties(
    String accessKey,
    String secretKey,
    @DefaultValue("false") boolean pathStyleAccess,
    @DefaultValue("15m") Duration presignedPutTtl) {

  static final Duration MAX_PRESIGNED_PUT_TTL = Duration.ofDays(7);

  public S3StorageProperties {
    if (accessKey == null || accessKey.isBlank()) {
      throw new IllegalArgumentException("okei.storage.s3.access-key is required");
    }
    if (secretKey == null || secretKey.isBlank()) {
      throw new IllegalArgumentException("okei.storage.s3.secret-key is required");
    }
    if (presignedPutTtl == null
        || presignedPutTtl.compareTo(Duration.ofSeconds(1)) < 0
        || presignedPutTtl.compareTo(MAX_PRESIGNED_PUT_TTL) > 0) {
      throw new IllegalArgumentException(
          "okei.storage.s3.presigned-put-ttl must be between 1 second and 7 days");
    }
  }

  @Override
  public String toString() {
    return "S3StorageProperties[accessKey="
        + accessKey
        + ", secretKey=(hidden), pathStyleAccess="
        + pathStyleAccess
        + ", presignedPutTtl="
        + presignedPutTtl
        + "]";
  }
}
