package io.github.okeimind.privacy;

import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Quem destrói: o tipo de ator da trilha ({@code platform} no expurgo agendado, {@code operator} na
 * união do runbook, ou quem aceitou o pedido), o id dele e a conta em nome de quem age, quando
 * houver. A destruição só repassa o ator ao gancho.
 */
public record DestructionActor(String type, @Nullable UUID id, @Nullable UUID onBehalfOf) {

  public DestructionActor {
    Objects.requireNonNull(type, "type");
  }

  public static DestructionActor platform() {
    return new DestructionActor("platform", null, null);
  }
}
