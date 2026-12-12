package io.github.okeimind.files.adapters.s3;

import io.github.okeimind.files.internal.StorageLocationRepository;
import io.github.okeimind.files.internal.StorageRouter;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Liga a porta de storage quando a aplicação tem banco, para ler as rotas, e a chave de acesso do
 * S3 configurada em {@code okei.storage.s3.access-key}. Sem um dos dois, nenhum bean de storage é
 * criado.
 *
 * <p>O {@link Clock} vem do módulo {@code shared}.
 */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnSingleCandidate(DataSource.class)
@ConditionalOnProperty(prefix = "okei.storage.s3", name = "access-key")
@EnableConfigurationProperties(S3StorageProperties.class)
public class S3StorageAutoConfiguration {

  @Bean
  StorageRouter storageRouter(DataSource dataSource) {
    return new StorageRouter(new StorageLocationRepository(dataSource));
  }

  @Bean
  S3StorageAdapter storagePort(
      StorageRouter storageRouter, S3StorageProperties properties, Clock clock) {
    return new S3StorageAdapter(storageRouter, properties, clock);
  }
}
