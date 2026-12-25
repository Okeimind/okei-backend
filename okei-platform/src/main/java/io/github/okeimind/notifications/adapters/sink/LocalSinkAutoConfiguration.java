package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.adapters.sink.SmtpSink.SmtpServer;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Liga os sinks do ambiente local nos perfis {@code local} e {@code test}, só junto do {@code
 * worker}, o papel que envia. O servidor é o de {@code spring.mail.host} e {@code
 * spring.mail.port}. Fora do modo local a subida é recusada pelo {@code LocalEnvironmentGuard},
 * porque os sinks são {@code @LocalAdapter}.
 */
@AutoConfiguration
@Profile("(local | test) & worker")
@ConditionalOnProperty({"spring.mail.host", "spring.mail.port"})
public class LocalSinkAutoConfiguration {

  @Bean
  LocalEmailSink localEmailSink(Environment environment, UuidV7Generator ids, Clock clock) {
    return new LocalEmailSink(server(environment), ids, clock);
  }

  @Bean
  LocalSmsSink localSmsSink(Environment environment, UuidV7Generator ids, Clock clock) {
    return new LocalSmsSink(server(environment), ids, clock);
  }

  private static SmtpServer server(Environment environment) {
    return new SmtpServer(
        environment.getRequiredProperty("spring.mail.host"),
        environment.getRequiredProperty("spring.mail.port", Integer.class));
  }
}
