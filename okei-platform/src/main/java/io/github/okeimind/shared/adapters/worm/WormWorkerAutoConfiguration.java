package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.WormPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * No perfil {@code worker}, a conferência da {@link WormPort} na subida ({@link WormStartupCheck}):
 * fora do modo local, sem a porta ou com o bucket de um dos ambientes fora do modo compliance, a
 * aplicação não sobe.
 */
@AutoConfiguration(after = LocalWormAutoConfiguration.class)
@Profile("worker")
public class WormWorkerAutoConfiguration {

  @Bean
  WormStartupCheck wormStartupCheck(ObjectProvider<WormPort> worm, Environment environment) {
    return new WormStartupCheck(worm, environment);
  }
}
