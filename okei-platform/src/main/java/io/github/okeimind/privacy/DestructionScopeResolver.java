package io.github.okeimind.privacy;

import java.util.Optional;
import java.util.UUID;

/**
 * Porta que resolve o {@code key_ref} para o signatário e o escopo da trilha. A implementação que
 * lê o signatário vem com o módulo dele; até lá, {@link #NONE} não conhece nenhum, e a destruição
 * grava só a lápide.
 */
@FunctionalInterface
public interface DestructionScopeResolver {

  /** Nenhum signatário conhecido. */
  DestructionScopeResolver NONE = keyRef -> Optional.empty();

  Optional<DestructionScope> resolve(UUID keyRef);
}
