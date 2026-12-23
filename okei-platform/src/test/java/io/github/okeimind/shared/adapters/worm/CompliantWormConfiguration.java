package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.WormPort;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Duplo da {@link WormPort} que reporta os buckets dos dois ambientes em modo compliance, para os
 * testes que sobem o {@code worker} fora do modo local. Junto, o teste define {@code
 * okei.worm.minimum-retention} ({@link #MINIMUM_RETENTION}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class CompliantWormConfiguration {

  /** Prazo mínimo de retenção que cabe na retenção padrão do duplo. */
  public static final String MINIMUM_RETENTION = "okei.worm.minimum-retention=P3650D";

  @Bean
  WormPort compliantWorm() {
    return new VersionAppendingWorm();
  }
}
