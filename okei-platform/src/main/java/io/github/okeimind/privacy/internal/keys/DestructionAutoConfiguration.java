package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.KeyDestruction;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.shared.WormPort;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Destruição de chave, só no perfil {@code worker}. Precisa do banco principal ({@code
 * signer_key_tombstone}, papel {@code app_worker}), do keystore e da {@link WormPort}; sem algum
 * deles, os beans não existem.
 */
@AutoConfiguration(
    after = KeysAutoConfiguration.class,
    afterName = {
      "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
      "io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration"
    })
@Profile("worker")
@ConditionalOnSingleCandidate(DataSource.class)
@ConditionalOnBean({KeyService.class, WormPort.class})
public class DestructionAutoConfiguration {

  @Bean
  JdbcSignerKeyTombstoneRepository signerKeyTombstoneRepository(DataSource main) {
    return new JdbcSignerKeyTombstoneRepository(main);
  }

  @Bean
  @ConditionalOnMissingBean
  DestructionScopeResolver destructionScopeResolver() {
    return DestructionScopeResolver.NONE;
  }

  @Bean
  @ConditionalOnMissingBean
  KeyDestructionHook keyDestructionHook() {
    return KeyDestructionHook.NONE;
  }

  @Bean
  KeyDestruction keyDestruction(
      KeyService keys,
      JdbcSignerKeyRepository keystore,
      JdbcSignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      DataSource main,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook) {
    return new KeyDestruction(keys, keystore, mainTombstones, worm, main, resolver, hook);
  }
}
