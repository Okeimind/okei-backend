package io.github.okeimind.audit.internal;

import java.util.Set;

/**
 * Tipos de evento automáticos, os únicos que o ator plataforma grava: expiração, selo, finalizador,
 * checkpoint e expurgo agendado. A lista é fixa aqui até o catálogo completo de tipos.
 */
public final class AutomaticEventTypes {

  public static final Set<String> TYPES =
      Set.of(
          "envelope.expired",
          "document.sealed",
          "envelope.finalized",
          "audit.checkpoint_created",
          "retention.purged");

  private AutomaticEventTypes() {}

  public static boolean contains(String type) {
    return TYPES.contains(type);
  }
}
