package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.privacy.KeyRequest.LockTimeouts;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A contagem de falhas de trava por partição, que a medição da reescrita relata. */
class KeyRequestTest {

  @Test
  void lockTimeoutsAreCountedByPartitionAgainstItsOwnRequests() {
    List<KeyRequest> requests =
        List.of(
            at(3, 1.0, KeyRequest.LOCK_TIMEOUT),
            at(3, 4.5, KeyRequest.LOCK_TIMEOUT),
            at(3, 2.0, KeyRequest.LOCK_TIMEOUT),
            at(3, 9.0, null),
            at(15, 7.0, KeyRequest.LOCK_TIMEOUT),
            at(15, 7.5, null),
            at(0, 1.0, null));

    List<LockTimeouts> timeouts = KeyRequest.lockTimeouts(requests);

    assertThat(timeouts)
        .containsExactly(new LockTimeouts(3, 4, 3, 3.5), new LockTimeouts(15, 2, 1, 0));
    assertThat(timeouts).extracting(LockTimeouts::percent).containsExactly(75.0, 50.0);
  }

  /** A espera pela conexão e as outras falhas não são da trava, mas são pedidos da partição. */
  @Test
  void otherFailuresAndUnknownPartitionsAreNotLockTimeouts() {
    List<KeyRequest> requests =
        List.of(
            at(3, 1.0, "57014"),
            at(4, 1.0, "sem conexão"),
            at(4, 2.0, KeyRequest.LOCK_TIMEOUT),
            at(-1, 1.0, KeyRequest.LOCK_TIMEOUT));

    assertThat(KeyRequest.lockTimeouts(requests)).containsExactly(new LockTimeouts(4, 2, 1, 0));
  }

  private static KeyRequest at(int partition, double second, @Nullable String failure) {
    return new KeyRequest(partition, (long) (second * 1e9), 1_000_000, failure);
  }
}
