package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.adapters.worm.SimulatedS3.Request;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * As cinco operações da API S3 que o {@link S3WormAdapter} pode usar, por literal, com os
 * parâmetros de cada uma. Qualquer outra requisição reprova, e a gravação com cabeçalho de Object
 * Lock também.
 */
public final class WormOperations {

  private static final Map<String, Set<String>> ALLOWED =
      Map.of(
          "PutObject", Set.of(),
          "GetObjectVersion", Set.of("versionId"),
          "ListObjectVersions", Set.of("versions", "prefix", "key-marker", "version-id-marker"),
          "GetObjectRetention", Set.of("retention", "versionId"),
          "GetObjectLockConfiguration", Set.of("object-lock"));

  private WormOperations() {}

  static boolean allowed(Request request) {
    Set<String> parameters = ALLOWED.get(request.operation());
    return parameters != null
        && parameters.containsAll(request.query().keySet())
        && request.objectLockHeaders().isEmpty();
  }

  /** Falha com a operação de cada requisição fora da lista. */
  public static void assertOnlyAllowed(Collection<Request> requests) {
    assertThat(requests.stream().filter(request -> !allowed(request)).toList())
        .extracting(request ->
            request.method()
                + " "
                + request.operation()
                + " "
                + request.query().keySet()
                + " "
                + request.objectLockHeaders())
        .as("requests outside the five operations")
        .isEmpty();
  }
}
