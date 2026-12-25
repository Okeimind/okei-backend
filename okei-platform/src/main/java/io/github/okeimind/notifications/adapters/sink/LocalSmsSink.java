package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.shared.LocalAdapter;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;

/** Sink de SMS do ambiente local: entrega ao Mailpit do {@code compose.yaml}. */
@LocalAdapter
public final class LocalSmsSink extends SmtpSink {

  LocalSmsSink(SmtpServer server, UuidV7Generator ids, Clock clock) {
    super(NotificationChannel.SMS, NotificationProvider.LOCAL_SINK, server, ids, clock);
  }
}
