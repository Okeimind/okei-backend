package io.github.okeimind.files.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StorageRouteNotFoundException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StorageRouterTest {

  private static final StorageLocation PRODUCTION_DOCUMENTS =
      new StorageLocation(
          UUID.randomUUID(),
          "local",
          URI.create("http://storage.test:8333"),
          "us-east-1",
          "okei-production-documents",
          StorageEnvironment.PRODUCTION,
          DataClass.DOCUMENTS);

  @Test
  void returnsTheRouteOfTheCombination() {
    StorageRouter router = new StorageRouter(lookup(PRODUCTION_DOCUMENTS));

    assertThat(router.route(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS))
        .isEqualTo(PRODUCTION_DOCUMENTS);
  }

  @Test
  void combinationWithoutRouteFailsWithAnExplicitError() {
    StorageRouter router = new StorageRouter(lookup(PRODUCTION_DOCUMENTS));

    assertThatThrownBy(() -> router.route(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS))
        .isInstanceOfSatisfying(
            StorageRouteNotFoundException.class,
            error -> {
              assertThat(error.environment()).isEqualTo(StorageEnvironment.SANDBOX);
              assertThat(error.dataClass()).isEqualTo(DataClass.DOCUMENTS);
            })
        .hasMessage("No storage route for environment sandbox and data class documents");
    assertThatThrownBy(() -> router.route(StorageEnvironment.PRODUCTION, DataClass.ANCHORS))
        .isInstanceOf(StorageRouteNotFoundException.class);
  }

  @Test
  void readsTheRouteOnEveryCall() {
    List<StorageLocation> rows = new ArrayList<>();
    StorageRouter router =
        new StorageRouter((environment, dataClass) ->
            rows.stream()
                .filter(row -> row.environment() == environment)
                .filter(row -> row.dataClass() == dataClass)
                .findFirst());

    assertThatThrownBy(() -> router.route(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS))
        .isInstanceOf(StorageRouteNotFoundException.class);
    rows.add(PRODUCTION_DOCUMENTS);
    assertThat(router.route(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS))
        .isEqualTo(PRODUCTION_DOCUMENTS);
  }

  private static StorageLocations lookup(StorageLocation... rows) {
    Map<String, StorageLocation> byRoute = new HashMap<>();
    for (StorageLocation row : rows) {
      byRoute.put(row.environment().value() + "/" + row.dataClass().value(), row);
    }
    return (environment, dataClass) ->
        Optional.ofNullable(byRoute.get(environment.value() + "/" + dataClass.value()));
  }
}
