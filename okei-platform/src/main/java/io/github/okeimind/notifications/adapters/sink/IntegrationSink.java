package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;

/**
 * Sink de um canal no ambiente de integração: entrega na caixa de teste do próprio ambiente. Não é
 * um adaptador local, porque esse ambiente roda fora do modo local.
 */
public final class IntegrationSink extends SmtpSink {

  IntegrationSink(
      NotificationChannel channel, SmtpServer server, UuidV7Generator ids, Clock clock) {
    super(channel, NotificationProvider.INTEGRATION_SINK, server, ids, clock);
  }
}
