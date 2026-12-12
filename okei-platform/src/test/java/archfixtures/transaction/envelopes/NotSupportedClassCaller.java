package archfixtures.transaction.envelopes;

import archfixtures.transaction.webhooks.WebhookOutbox;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Isca: {@code @Transactional} da classe com {@code NOT_SUPPORTED} suspende a transação. */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class NotSupportedClassCaller {

  private final WebhookOutbox outbox = new WebhookOutbox();

  public void send() {
    outbox.outbox("sent");
  }
}
