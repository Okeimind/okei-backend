package io.github.okeimind.ops.internal.guard;

import static io.github.okeimind.ops.internal.guard.MainTriggerExpectations.byName;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A lista fixa do código é a escrita no teste, gatilho por gatilho e função por função. */
class MainTriggersTest {

  @Test
  void theListOfTheCodeIsTheListOfTheTest() {
    assertThat(MainTriggerExpectations.triggers()).hasSize(27).doesNotHaveDuplicates();
    assertThat(byName(MainTriggers.TRIGGERS)).isEqualTo(byName(MainTriggerExpectations.triggers()));
    assertThat(MainTriggers.TRIGGERS).hasSize(27);
  }

  @Test
  void theFunctionsOfTheCodeAreTheFunctionsOfTheTest() {
    assertThat(MainTriggerExpectations.functions()).hasSize(19).doesNotHaveDuplicates();
    assertThat(MainTriggers.FUNCTIONS)
        .containsExactlyInAnyOrderElementsOf(MainTriggerExpectations.functions());
  }

  /**
   * Função sem gatilho, ou gatilho sem função na lista, deixaria um corpo sem conferência. Só as
   * chamadas por outra função não têm gatilho.
   */
  @Test
  void everyTriggerHasItsFunctionInTheListAndEveryFunctionIsUsed() {
    assertThat(MainTriggers.TRIGGERS.stream().map(MainTriggers.Trigger::function).distinct())
        .containsExactlyInAnyOrderElementsOf(
            MainTriggers.FUNCTIONS.stream()
                .filter(function -> !MainTriggerExpectations.CALLERS.containsKey(function.name()))
                .map(function -> "public." + function.signature())
                .toList());
  }

  /** As chamadas escritas no código são as dos corpos das migrações, nem mais nem menos. */
  @Test
  void theCallsOfTheListAreTheOnesInTheBodies() {
    Map<String, String> bodies = SimulatedCatalog.bodies();

    for (String function : MainTriggerExpectations.functionNames()) {
      assertThat(MainTriggers.CALLS.getOrDefault(function, Set.of()))
          .as(function)
          .isEqualTo(MainTriggerExpectations.called(bodies, function));
    }
    MainTriggerExpectations.CALLERS.forEach((called, callers) ->
        assertThat(
                MainTriggers.CALLS.entrySet().stream()
                    .filter(entry -> entry.getValue().contains(called))
                    .map(Map.Entry::getKey))
            .containsExactlyInAnyOrderElementsOf(callers));
    assertThat(MainTriggerExpectations.functionNames()).containsAll(MainTriggers.CALLS.keySet());
  }

  @Test
  void theTableLabelsAreTheFixedOnes() {
    assertThat(MainTriggers.TABLES).containsExactlyElementsOf(MainTriggerExpectations.TABLES);
  }
}
