package io.github.okeimind.sealing.signer;

import java.time.Duration;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Registro das conexões recusadas antes da autenticação. Qualquer um que alcança a porta as
 * provoca, então cada motivo tem no máximo uma linha por intervalo, só com a contagem. A primeira
 * recusa depois de um intervalo quieto sai na hora; as seguintes esperam o fim dele.
 */
final class HandshakeRefusals {

  static final Duration INTERVAL = Duration.ofSeconds(60);

  /** Roda a tarefa uma vez, depois do intervalo. */
  @FunctionalInterface
  interface Timer {
    void after(Duration interval, Runnable task);
  }

  private final SignerEvents events;
  private final Timer timer;
  private final Map<HandshakeRefusal, Long> pending = new EnumMap<>(HandshakeRefusal.class);
  private final Set<HandshakeRefusal> waiting = EnumSet.noneOf(HandshakeRefusal.class);

  HandshakeRefusals(SignerEvents events, Timer timer) {
    this.events = events;
    this.timer = timer;
  }

  synchronized void count(HandshakeRefusal reason) {
    events.countRefused(reason);
    pending.merge(reason, 1L, Long::sum);
    if (!waiting.contains(reason)) {
      write(reason);
    }
  }

  private void write(HandshakeRefusal reason) {
    timer.after(INTERVAL, () -> intervalEnded(reason));
    waiting.add(reason);
    events.handshakesRefused(reason, pending.remove(reason));
  }

  private synchronized void intervalEnded(HandshakeRefusal reason) {
    waiting.remove(reason);
    if (pending.containsKey(reason)) {
      write(reason);
    }
  }

  /** Na parada, o que o intervalo em curso ainda não mostrou. */
  synchronized void flush() {
    pending.forEach(events::handshakesRefused);
    pending.clear();
  }
}
