package io.github.okeimind.sealing.signer;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Registro das conexões recusadas antes da autenticação. Qualquer um que alcança a porta as
 * provoca, então cada motivo tem no máximo uma linha por intervalo, só com a contagem. A primeira
 * recusa depois de um intervalo quieto sai na hora; as seguintes esperam o fim dele.
 *
 * <p>Quem decide se já cabe outra linha é o relógio. O temporizador só mostra o resto da contagem
 * quando as recusas param; se ele atrasa, falha ou dispara mais de uma vez, a conta continua certa.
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
  private final Map<HandshakeRefusal, Long> lastLine = new EnumMap<>(HandshakeRefusal.class);
  private final LongSupplier nanoTime;

  HandshakeRefusals(SignerEvents events, Timer timer, LongSupplier nanoTime) {
    this.events = events;
    this.timer = timer;
    this.nanoTime = nanoTime;
  }

  synchronized void count(HandshakeRefusal reason) {
    events.countRefused(reason);
    pending.merge(reason, 1L, Long::sum);
    writeIfDue(reason);
  }

  private synchronized void writeIfDue(HandshakeRefusal reason) {
    long now = nanoTime.getAsLong();
    Long last = lastLine.get(reason);
    if (!pending.containsKey(reason) || last != null && now - last < INTERVAL.toNanos()) {
      return;
    }
    lastLine.put(reason, now);
    events.handshakesRefused(reason, pending.remove(reason));
    timer.after(INTERVAL, () -> writeIfDue(reason));
  }

  /** Na parada, o que o intervalo em curso ainda não mostrou. */
  synchronized void flush() {
    pending.forEach(events::handshakesRefused);
    pending.clear();
  }
}
