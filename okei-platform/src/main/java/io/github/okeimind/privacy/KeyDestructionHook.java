package io.github.okeimind.privacy;

import org.jspecify.annotations.Nullable;

/**
 * Ponto de extensão da transação do passo 2 da destruição, no banco principal. É chamado dentro
 * dessa transação, só quando a lápide do principal foi inserida nela e o signatário é conhecido.
 * Quem grava aqui (o evento de destruição da trilha) usa o mesmo {@code DataSource} do principal e
 * entra na transação; uma exceção desfaz a lápide e para a destruição antes do keystore.
 */
@FunctionalInterface
public interface KeyDestructionHook {

  /** Gancho padrão: não faz nada. */
  KeyDestructionHook NONE = (tombstone, scope, actor) -> {};

  void tombstoneInserted(
      Tombstone tombstone, DestructionScope scope, @Nullable DestructionActor actor);
}
