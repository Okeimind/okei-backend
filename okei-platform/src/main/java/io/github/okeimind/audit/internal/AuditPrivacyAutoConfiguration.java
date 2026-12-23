package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditHmac;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.crypto.TrailHmac;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Ligações da trilha com a {@code privacy}: o HMAC dos campos pessoais sobre o {@link TrailHmac},
 * e, no perfil {@code worker}, o evento {@code signer.key_destroyed} no gancho da destruição de
 * chave e o item 3 do verificador de destruição. A dependência vai da {@code audit} para a {@code
 * privacy}; a {@code privacy} não conhece a trilha.
 *
 * <p>Roda antes da configuração da destruição, que só cria o gancho que não faz nada quando nenhum
 * outro existe.
 */
@AutoConfiguration(
    after = AuditAutoConfiguration.class,
    afterName = "io.github.okeimind.privacy.internal.crypto.CryptoAutoConfiguration",
    beforeName = "io.github.okeimind.privacy.internal.keys.DestructionAutoConfiguration")
public class AuditPrivacyAutoConfiguration {

  @Bean
  @ConditionalOnBean(TrailHmac.class)
  AuditHmac auditHmac(TrailHmac hmac) {
    return new AuditHmac(hmac);
  }

  @Bean
  @Profile("worker")
  @ConditionalOnBean(AuditTrail.class)
  KeyDestructionHook keyDestroyedEventHook(AuditTrail trail) {
    return new KeyDestroyedEventHook(trail);
  }

  @Bean
  @Profile("worker")
  @ConditionalOnSingleCandidate(DataSource.class)
  DestructionVerifier.Check destroyedKeyEventCheck(DataSource dataSource) {
    return new DestroyedKeyEventCheck(dataSource);
  }
}
