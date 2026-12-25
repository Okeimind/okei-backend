package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Job de um lote reivindicado e o destino dele neste processo. De reivindicado ele sai uma vez só,
 * para começado, pelo laço, ou para devolvido, pela parada. A troca é atômica: de duas tentativas
 * simultâneas, uma vence, e a outra recebe {@code false} e não faz nada com o job.
 *
 * <p>O destino fica na memória porque só este processo tem o token do lease, e porque uma marca de
 * início no banco só apareceria no {@code COMMIT} da transação do próprio job.
 */
final class JobClaim {

  private enum State {
    CLAIMED,
    STARTED,
    RELEASED
  }

  private final ClaimedJob job;
  private final AtomicReference<State> state = new AtomicReference<>(State.CLAIMED);

  JobClaim(ClaimedJob job) {
    this.job = job;
  }

  ClaimedJob job() {
    return job;
  }

  /** {@code true} para quem pode chamar o tratador. */
  boolean start() {
    return state.compareAndSet(State.CLAIMED, State.STARTED);
  }

  /** {@code true} para quem pode devolver o job à fila. */
  boolean release() {
    return state.compareAndSet(State.CLAIMED, State.RELEASED);
  }
}
