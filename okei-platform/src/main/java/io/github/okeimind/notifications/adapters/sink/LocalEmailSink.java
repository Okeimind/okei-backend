package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.shared.LocalAdapter;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;

/** Sink de e-mail do ambiente local: entrega ao Mailpit do {@code compose.yaml}. */
@LocalAdapter
public final class LocalEmailSink extends SmtpSink {

  LocalEmailSink(SmtpServer server, UuidV7Generator ids, Clock clock) {
    super(NotificationChannel.EMAIL, NotificationProvider.LOCAL_SINK, server, ids, clock);
  }
}
