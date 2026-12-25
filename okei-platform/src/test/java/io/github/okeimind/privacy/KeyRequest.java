package io.github.okeimind.privacy;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/**
 * Um pedido ao keystore durante uma medição: a partição da chave, a chegada e a duração em
 * nanossegundos, e o SQLSTATE da falha, nulo se deu certo. A partição é negativa quando não se sabe
 * qual é.
 */
record KeyRequest(int partition, long arrived, long nanos, @Nullable String failure) {

  static final int PARTITIONS = 16;

  /** O servidor desistiu de esperar a trava, no {@code lock_timeout}. */
  static final String LOCK_TIMEOUT = "55P03";

  /** Nenhuma conexão do pool ficou livre a tempo. */
  static final String NO_CONNECTION = "sem conexão";

  /**
   * As falhas de trava de uma partição: os pedidos feitos a ela, quantos falharam e o tempo entre a
   * chegada do primeiro e a do último que falhou, em segundos.
   */
  record LockTimeouts(int partition, long requests, long failures, double seconds) {

    double percent() {
      return 100.0 * failures / requests;
    }
  }

  /** As partições com falha de trava, em ordem; a que não teve nenhuma fica de fora. */
  static List<LockTimeouts> lockTimeouts(Collection<KeyRequest> requests) {
    return IntStream.range(0, PARTITIONS)
        .mapToObj(partition -> lockTimeouts(partition, requests))
        .filter(timeouts -> timeouts.failures() > 0)
        .toList();
  }

  private static LockTimeouts lockTimeouts(int partition, Collection<KeyRequest> requests) {
    List<KeyRequest> own = requests.stream().filter(r -> r.partition() == partition).toList();
    var arrivals =
        own.stream()
            .filter(r -> Objects.equals(r.failure(), LOCK_TIMEOUT))
            .mapToLong(KeyRequest::arrived)
            .summaryStatistics();
    double seconds = arrivals.getCount() == 0 ? 0 : (arrivals.getMax() - arrivals.getMin()) / 1e9;
    return new LockTimeouts(partition, own.size(), arrivals.getCount(), seconds);
  }
}
