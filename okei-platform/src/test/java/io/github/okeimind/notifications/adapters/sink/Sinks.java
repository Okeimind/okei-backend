package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.adapters.sink.SmtpSink.SmtpServer;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/** Constrói cada sink para os testes de fora do pacote, com o servidor em {@code 127.0.0.1}. */
public final class Sinks {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC);

  private Sinks() {}

  public static NotificationPort local(NotificationChannel channel, int port) {
    return switch (channel) {
      case EMAIL -> new LocalEmailSink(server(port), new UuidV7Generator(CLOCK), CLOCK);
      case SMS -> new LocalSmsSink(server(port), new UuidV7Generator(CLOCK), CLOCK);
    };
  }

  public static NotificationPort integration(NotificationChannel channel, int port) {
    return new IntegrationSink(channel, server(port), new UuidV7Generator(CLOCK), CLOCK);
  }

  private static SmtpServer server(int port) {
    return new SmtpServer("127.0.0.1", port);
  }
}
