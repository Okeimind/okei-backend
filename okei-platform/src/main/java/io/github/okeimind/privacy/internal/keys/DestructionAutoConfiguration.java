package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.KeyDestruction;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.TombstoneUnion;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.tenancy.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Destruição de chave, união das lápides e verificador, só no perfil {@code worker}. Precisa do
 * banco principal ({@code signer_key_tombstone}, papel {@code app_worker}), do keystore e da {@link
 * WormPort}; sem algum deles, os beans não existem. Com o {@link TenantContext}, a transação do
 * passo 2 da destruição abre o contexto da conta do signatário, e o gancho grava nela. As tarefas
 * diárias ficam em {@link KeyMaintenanceAutoConfiguration}.
 */
@AutoConfiguration(
    after = KeysAutoConfiguration.class,
    afterName = {
      "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
      "io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration",
      "io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration",
      "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration"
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
      KeyDestructionHook hook,
      ObjectProvider<TenantContext> tenants) {
    TenantContext tenant = tenants.getIfAvailable();
    return tenant == null
        ? new KeyDestruction(keys, keystore, mainTombstones, worm, main, resolver, hook)
        : new KeyDestruction(keys, keystore, mainTombstones, worm, main, tenant, resolver, hook);
  }

  @Bean
  TombstoneUnion tombstoneUnion(KeyDestruction destruction) {
    return new TombstoneUnion(destruction);
  }

  @Bean
  DestructionVerifier destructionVerifier(
      JdbcSignerKeyRepository keystore,
      JdbcSignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      Clock clock,
      ObjectProvider<MeterRegistry> registry,
      ObjectProvider<DestructionVerifier.Check> checks) {
    return new DestructionVerifier(
        keystore,
        mainTombstones,
        worm,
        registry.getIfAvailable(SimpleMeterRegistry::new),
        clock,
        checks.orderedStream().toList());
  }
}
