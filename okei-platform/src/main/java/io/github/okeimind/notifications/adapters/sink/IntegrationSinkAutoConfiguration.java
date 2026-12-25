package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.adapters.sink.SmtpSink.SmtpServer;
import io.github.okeimind.notifications.internal.NotificationEnvironment;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Liga o sink do ambiente de integração, um por canal, só no papel {@code worker}, com a
 * propriedade ligada e {@code okei.environment} igual a {@code integration}. O servidor da caixa de
 * teste vem de propriedade, sem valor padrão. A propriedade ligada em outro ambiente é recusada
 * pelo {@link NotificationEnvironment}.
 */
@AutoConfiguration
@Profile("worker & !local & !test")
@Conditional(IntegrationSinkAutoConfiguration.EnabledInIntegration.class)
public class IntegrationSinkAutoConfiguration {

  static final String HOST = "okei.notifications.integration-sink.host";
  static final String PORT = "okei.notifications.integration-sink.port";

  @Bean
  IntegrationSink integrationEmailSink(Environment environment, UuidV7Generator ids, Clock clock) {
    return new IntegrationSink(NotificationChannel.EMAIL, server(environment), ids, clock);
  }

  @Bean
  IntegrationSink integrationSmsSink(Environment environment, UuidV7Generator ids, Clock clock) {
    return new IntegrationSink(NotificationChannel.SMS, server(environment), ids, clock);
  }

  private static SmtpServer server(Environment environment) {
    String host = environment.getProperty(HOST);
    if (host == null || host.isBlank()) {
      throw new IllegalStateException("Refusing to start: configure " + HOST);
    }
    return new SmtpServer(host.strip(), port(environment.getProperty(PORT, "")));
  }

  private static int port(String value) {
    if (value.matches("[0-9]{1,5}")) {
      int port = Integer.parseInt(value);
      if (port >= 1 && port <= 65535) {
        return port;
      }
    }
    throw new IllegalStateException(
        "Refusing to start: " + PORT + " must be a port from 1 to 65535");
  }

  static final class EnabledInIntegration implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      Environment environment = context.getEnvironment();
      return NotificationEnvironment.isSinkEnabled(environment)
          && NotificationEnvironment.isIntegration(environment);
    }
  }
}
