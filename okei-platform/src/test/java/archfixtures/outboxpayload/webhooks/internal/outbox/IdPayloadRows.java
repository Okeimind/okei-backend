package archfixtures.outboxpayload.webhooks.internal.outbox;

import archfixtures.outboxpayload.audit.AppendedEvent;
import java.util.Map;
import java.util.UUID;

/** Montador que recebe só ids, textos e o retorno do append. */
public class IdPayloadRows {

  public Map<String, String> write(AppendedEvent appended, UUID signer, String status) {
    return Map.of("type", appended.type(), "signer_id", signer.toString(), "status", status);
  }
}
