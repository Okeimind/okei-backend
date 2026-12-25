package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Pedido de parada do laço da fila. Depois dele, o laço não reivindica mais nada, e o job de um
 * lote já reivindicado só começa enquanto houver prazo. Cada partida do laço tem o seu pedido.
 *
 * <p>Guarda também o lote em curso, para a parada devolver à fila o que não começou.
 */
class JobStop {

  private final Duration deadline;
  private final LongSupplier nanoTime;
  private long requestedAt;
  private boolean requested;
  private List<JobClaim> batch = List.of();

  JobStop(Duration deadline, LongSupplier nanoTime) {
    this.deadline = deadline;
    this.nanoTime = nanoTime;
  }

  /** O prazo conta do primeiro pedido. */
  synchronized void request() {
    if (!requested) {
      requestedAt = nanoTime.getAsLong();
      requested = true;
    }
  }

  synchronized boolean requested() {
    return requested;
  }

  /** O lote que o laço vai executar, no lugar do anterior. */
  synchronized void batch(List<JobClaim> claimed) {
    batch = List.copyOf(claimed);
  }

  synchronized List<JobClaim> batch() {
    return batch;
  }

  /** O prazo da parada acabou: nenhum job começa mais. */
  synchronized boolean expired() {
    return requested && nanoTime.getAsLong() - requestedAt >= deadline.toNanos();
  }
}
