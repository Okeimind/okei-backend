package io.github.okeimind.shared.adapters.worm;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Profile;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Liga o {@link S3WormAdapter} fora do modo local, nos perfis que recebem a porta ({@code api},
 * {@code worker} e {@code seal}), quando há configuração em {@code okei.worm.provider.*}. Com parte
 * dela, a aplicação não sobe, e a mensagem nomeia o que falta. Sem nenhuma, não há bean da WORM, e
 * o {@code worker} é recusado pela conferência de subida da aplicação. Com o perfil {@code local}
 * ou {@code test}, vale só o adaptador local, e no {@code validator} não há bean da WORM.
 */
@AutoConfiguration(after = LocalWormAutoConfiguration.class)
@Profile("!local & !test & (api | worker | seal)")
@Conditional(S3WormAutoConfiguration.ProviderConfigured.class)
@EnableConfigurationProperties(S3WormProperties.class)
public class S3WormAutoConfiguration {

  @Bean(destroyMethod = "close")
  S3WormClients s3WormClients(S3WormProperties properties) {
    return new S3WormClients(properties.requireComplete());
  }

  @Bean
  S3WormAdapter s3WormAdapter(S3WormClients clients, S3WormProperties properties) {
    S3WormProperties.Settings settings = properties.requireComplete();
    return new S3WormAdapter(clients, settings.buckets(), settings.writeMode());
  }

  /** Alguma das propriedades obrigatórias tem valor; em branco conta como ausente. */
  static final class ProviderConfigured extends SpringBootCondition {

    @Override
    public ConditionOutcome getMatchOutcome(
        ConditionContext context, AnnotatedTypeMetadata metadata) {
      ConditionMessage.Builder message = ConditionMessage.forCondition("WORM provider");
      for (String property : S3WormProperties.REQUIRED) {
        String value = context.getEnvironment().getProperty(property);
        if (value != null && !value.isBlank()) {
          return ConditionOutcome.match(message.found("property").items(property));
        }
      }
      return ConditionOutcome.noMatch(message.because("no property is set"));
    }
  }
}
