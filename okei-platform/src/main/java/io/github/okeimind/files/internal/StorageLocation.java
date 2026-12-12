package io.github.okeimind.files.internal;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;

/**
 * Linha de {@code storage_location}: a rota de uma combinação de ambiente e classe de dado.
 *
 * @param id id da rota, gravado junto de cada objeto
 * @param provider nome do provedor, só para identificação
 * @param endpoint endereço da API S3 do provedor
 * @param region região usada na assinatura
 * @param bucket bucket dos objetos da rota
 * @param environment ambiente do tenant
 * @param dataClass classe de dado
 */
public record StorageLocation(
    UUID id,
    String provider,
    URI endpoint,
    String region,
    String bucket,
    StorageEnvironment environment,
    DataClass dataClass) {

  public StorageLocation {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(endpoint, "endpoint");
    Objects.requireNonNull(region, "region");
    Objects.requireNonNull(bucket, "bucket");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(dataClass, "dataClass");
  }
}
