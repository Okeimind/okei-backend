package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.shared.UuidV7Generator;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * Tratador do envio, só no papel {@code worker} com banco. Ele nasce quando existem a porta e a
 * fonte de conteúdo; sem uma delas, a aplicação sobe e o {@link SendHandlerStatus} avisa. A
 * montagem de cada adaptador e a de cada fonte vêm antes desta.
 */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = {
      "io.github.okeimind.notifications.adapters.sink.LocalSinkAutoConfiguration",
      "io.github.okeimind.notifications.adapters.sink.IntegrationSinkAutoConfiguration"
    })
@Profile("worker")
@ConditionalOnSingleCandidate(DataSource.class)
public class NotificationSendAutoConfiguration {

  @Bean
  @ConditionalOnBean({NotificationPort.class, NotificationContentSource.class})
  OtpSendHandler otpSendHandler(
      ObjectProvider<NotificationPort> ports,
      NotificationContentSource source,
      DataSource dataSource,
      MeterRegistry registry,
      UuidV7Generator ids,
      Clock clock) {
    return new OtpSendHandler(
        ports.orderedStream().toList(),
        source,
        new NotificationRepository(dataSource),
        new NotificationMetrics(registry),
        ids,
        clock);
  }

  @Bean
  SendHandlerStatus sendHandlerStatus(ListableBeanFactory beans, MeterRegistry registry) {
    return new SendHandlerStatus(beans, registry);
  }
}
