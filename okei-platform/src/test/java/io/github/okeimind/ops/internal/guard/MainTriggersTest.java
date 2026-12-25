package io.github.okeimind.ops.internal.guard;

import static io.github.okeimind.ops.internal.guard.MainTriggerExpectations.byName;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** A lista fixa do código é a escrita no teste, gatilho por gatilho e função por função. */
class MainTriggersTest {

  @Test
  void theListOfTheCodeIsTheListOfTheTest() {
    assertThat(MainTriggerExpectations.triggers()).hasSize(25).doesNotHaveDuplicates();
    assertThat(byName(MainTriggers.TRIGGERS)).isEqualTo(byName(MainTriggerExpectations.triggers()));
    assertThat(MainTriggers.TRIGGERS).hasSize(25);
  }

  @Test
  void theFunctionsOfTheCodeAreTheFunctionsOfTheTest() {
    assertThat(MainTriggerExpectations.functions()).hasSize(16).doesNotHaveDuplicates();
    assertThat(MainTriggers.FUNCTIONS)
        .containsExactlyInAnyOrderElementsOf(MainTriggerExpectations.functions());
  }

  /** Função sem gatilho, ou gatilho sem função na lista, deixaria um corpo sem conferência. */
  @Test
  void everyTriggerHasItsFunctionInTheListAndEveryFunctionIsUsed() {
    assertThat(MainTriggers.TRIGGERS.stream().map(MainTriggers.Trigger::function).distinct())
        .containsExactlyInAnyOrderElementsOf(
            MainTriggers.FUNCTIONS.stream()
                .map(function -> "public." + function.name() + "()")
                .toList());
  }

  @Test
  void theTableLabelsAreTheFixedOnes() {
    assertThat(MainTriggers.TABLES).containsExactlyElementsOf(MainTriggerExpectations.TABLES);
  }
}
