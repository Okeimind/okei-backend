package archfixtures.outboxpayload.webhooks.internal.outbox;

import java.util.Map;
import java.util.UUID;

/** Isca em dois saltos: busca a referência do signatário pelo {@link ReferenceLookup}. */
public class SignerReferenceRows {

  private final ReferenceLookup references = new ReferenceLookup();

  public Map<String, String> write(UUID signerId) {
    return Map.of("signer_external_reference", references.of(signerId));
  }
}
