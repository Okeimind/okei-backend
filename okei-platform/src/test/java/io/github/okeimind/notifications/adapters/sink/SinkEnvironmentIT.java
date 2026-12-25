package io.github.okeimind.notifications.adapters.sink;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.notifications.Accepted;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.internal.NotificationsAutoConfiguration;
import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.github.okeimind.shared.UuidV7Generator;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** O sink do ambiente de integração, fora do modo local, entrega no servidor da propriedade. */
class SinkEnvironmentIT {

  private static Mailbox mailbox;

  @BeforeAll
  static void requireTheMailbox() {
    mailbox = Mailbox.required("SinkEnvironmentIT");
  }

  @AfterAll
  static void close() {
    if (mailbox != null) {
      mailbox.close();
    }
  }

  private static ApplicationContextRunner application() {
    return new ApplicationContextRunner()
        .withPropertyValues(
            "spring.profiles.active=worker",
            "okei.environment=integration",
            "okei.notifications.integration-sink.enabled=true",
            "okei.notifications.integration-sink.host=127.0.0.1",
            "okei.notifications.integration-sink.port=" + mailbox.smtpPort())
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(UuidV7Generator.class, () -> new UuidV7Generator(Clock.systemUTC()))
        .withBean(LocalEnvironmentGuard.class)
        .withConfiguration(
            AutoConfigurations.of(
                NotificationsAutoConfiguration.class,
                LocalSinkAutoConfiguration.class,
                IntegrationSinkAutoConfiguration.class));
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void theMessageOfEachChannelArrivesAtTheTestMailbox(NotificationChannel channel) {
    String code = NotificationTestData.code();
    NotificationRequest request = NotificationTestData.to(channel, code);
    application()
        .run(started -> {
          assertThat(started).hasNotFailed();
          NotificationPort port =
              started.getBeansOfType(NotificationPort.class).values().stream()
                  .filter(candidate -> candidate.channel() == channel)
                  .findFirst()
                  .orElseThrow();
          assertThat(port).isInstanceOf(IntegrationSink.class);

          Accepted accepted = port.send(request);

          String raw = mailbox.raw(accepted.providerMessageId());
          MimeMessage message =
              new MimeMessage(
                  Session.getInstance(new Properties()),
                  new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)));
          assertThat(message.getContentType()).startsWith("text/plain");
          assertThat(message.getContent().toString()).contains(code);
          assertThat(message.getHeader("X-Okei-Channel")).containsExactly(channel.value());
          assertThat(raw).doesNotContainIgnoringCase("http://", "https://", "<img");
          if (channel == NotificationChannel.SMS) {
            assertThat(message.getHeader("X-Okei-Masked-Destination"))
                .containsExactly(request.destination().masked());
            assertThat(raw).doesNotContain(request.destination().reveal().substring(1));
          } else {
            assertThat(message.getHeader("To")).containsExactly(request.destination().reveal());
          }
        });
  }
}
