package io.github.okeimind.tenancy.environment;

import io.github.okeimind.files.StoragePort;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;

/**
 * Liga o {@link EnvironmentStorageAccess} quando a aplicação tem a porta de storage. A ordem é dada
 * pelo nome da configuração do adaptador, sem dependência da classe dele.
 */
@AutoConfiguration(afterName = "io.github.okeimind.files.adapters.s3.S3StorageAutoConfiguration")
public class EnvironmentStorageAutoConfiguration {

  /** A condição fica no método, como nas outras configurações automáticas da aplicação. */
  @Bean
  @ConditionalOnSingleCandidate(StoragePort.class)
  EnvironmentStorageAccess environmentStorageAccess(StoragePort storage) {
    return new EnvironmentStorageAccess(storage);
  }
}
