package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.time.Duration;
import java.util.Objects;

/**
 * Evento retroativo ({@code retroactive_event}): o {@code occurred_at} fica mais de {@code
 * gapLimit} antes do {@code genTime} do primeiro checkpoint que o cobre, fora de uma lacuna. É
 * sinal e não reprova.
 *
 * @param lead quanto o {@code genTime} do checkpoint fica depois do {@code occurred_at}
 */
public record RetroactiveEvent(AuditScope scope, long seq, long checkpointId, Duration lead) {

  /** Código do sinal. */
  public static final String CODE = "retroactive_event";

  public RetroactiveEvent {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(lead, "lead");
  }
}
