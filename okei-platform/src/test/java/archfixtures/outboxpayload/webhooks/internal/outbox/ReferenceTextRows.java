package archfixtures.outboxpayload.webhooks.internal.outbox;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Montador que recebe as referências do integrador como texto, já lidas por quem chama. */
public class ReferenceTextRows {

  public Map<String, String> write(
      UUID signerId, String envelopeReference, String signerReference) {
    Map<String, String> fields = new HashMap<>();
    fields.put("signer_id", signerId.toString());
    fields.put("external_reference", envelopeReference);
    fields.put("signer_external_reference", signerReference);
    return fields;
  }
}
