package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditCatalog;
import io.github.okeimind.audit.AuditEventTypes;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.privacy.DestructionActor;
import io.github.okeimind.privacy.DestructionScope;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.Tombstone;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Evento {@code signer.key_destroyed} na trilha do envelope do signatário, gravado pelo gancho da
 * destruição de chave, dentro da transação em que a lápide do principal foi inserida. A destruição
 * abre essa transação no contexto de tenant da conta do envelope; o {@code append} entra nela.
 *
 * <p>O evento leva {@code signer_id}, {@code key_ref}, motivo e {@code destroyed_at}, sem dado
 * pessoal. O ator vem do {@code ActorContext} de quem chamou a destruição, como em todo {@code
 * append}; o {@link DestructionActor} que a destruição repassa não entra no evento. Uma recusa do
 * {@code append} sai como exceção e desfaz a lápide.
 */
public final class KeyDestroyedEventHook implements KeyDestructionHook {

  private final AuditTrail trail;

  public KeyDestroyedEventHook(AuditTrail trail) {
    this.trail = Objects.requireNonNull(trail, "trail");
  }

  @Override
  public void tombstoneInserted(
      Tombstone tombstone, DestructionScope scope, @Nullable DestructionActor actor) {
    if (!AuditScope.Type.ENVELOPE.value().equals(scope.trailScopeType())) {
      throw new IllegalArgumentException("the key destruction event goes to an envelope trail");
    }
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("signer_id", scope.signerId().toString());
    data.put("key_ref", tombstone.keyRef().toString());
    data.put("reason", tombstone.reason().value());
    data.put("destroyed_at", AuditCatalog.instant(tombstone.destroyedAt()));
    trail.append(
        AuditScope.envelope(scope.trailScopeId()), AuditEventTypes.SIGNER_KEY_DESTROYED, data);
  }

  @Override
  public String toString() {
    return "KeyDestroyedEventHook";
  }
}
