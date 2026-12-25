package io.github.okeimind.notifications;

import io.github.okeimind.notifications.adapters.sink.FakeSmtpServer.Recipient;
import io.github.okeimind.notifications.internal.MessageContent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Duplo da porta: guarda os textos aceitos, ou recusa. Sem servidor, fica indisponível. */
public final class RecordingPort implements NotificationPort {

  private final NotificationChannel channel;
  private final @Nullable Recipient recipient;
  private final List<String> texts = new ArrayList<>();

  RecordingPort(NotificationChannel channel, @Nullable Recipient recipient) {
    this.channel = channel;
    this.recipient = recipient;
  }

  List<String> texts() {
    return texts;
  }

  @Override
  public NotificationChannel channel() {
    return channel;
  }

  @Override
  public NotificationProvider provider() {
    return NotificationProvider.LOCAL_SINK;
  }

  @Override
  public Duration deadline() {
    return Duration.ofSeconds(1);
  }

  @Override
  public Accepted send(NotificationRequest request) {
    if (request.channel() != channel) {
      throw new IllegalArgumentException("the request belongs to another channel");
    }
    String text = MessageContent.render(request).text();
    if (recipient == Recipient.REFUSED) {
      throw new NotificationRejectedException();
    }
    if (recipient != Recipient.ACCEPTED) {
      throw new NotificationUnavailableException();
    }
    texts.add(text);
    return new Accepted("recorded-" + texts.size());
  }
}
