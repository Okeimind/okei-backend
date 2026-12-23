package archfixtures.outboxdeps.webhooks.internal.outbox;

import java.util.UUID;

/** Escritor que grava todo tipo marcado, sem olhar endpoint nem inscrição. */
public class PlainOutboxRows {

  public UUID write(String type) {
    return UUID.nameUUIDFromBytes(type.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
}
