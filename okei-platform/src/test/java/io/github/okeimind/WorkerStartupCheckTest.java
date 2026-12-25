package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * A lista de beans que a recusa de subida do {@code worker} exige: cada nome é de uma classe que
 * existe, e um nome sem classe conta como bean que falta. Sem isso, renomear uma classe da âncora
 * deixaria a recusa sem efeito.
 */
class WorkerStartupCheckTest {

  @Test
  void everyRequiredBeanIsAnExistingClass() {
    assertThat(WorkerStartupCheck.REQUIRED_BEANS)
        .containsExactly(
            "io.github.okeimind.audit.anchor.AnchorJob",
            "io.github.okeimind.audit.anchor.AnchorConferenceJob",
            "io.github.okeimind.privacy.KeyDestruction",
            "io.github.okeimind.privacy.TombstoneUnion",
            "io.github.okeimind.privacy.DestructionVerifier",
            "io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules",
            "io.github.okeimind.ops.internal.guard.MainTriggerGuardJob")
        .allSatisfy(name -> assertThatCode(() -> Class.forName(name)).doesNotThrowAnyException());
  }

  @Test
  void aNameWithoutAClassCountsAsAMissingBean() {
    DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    beans.registerSingleton("present", new StringBuilder());
    WorkerStartupCheck check = new WorkerStartupCheck(beans, new MockEnvironment());

    assertThat(hasBean(check, "java.lang.StringBuilder")).isTrue();
    assertThat(hasBean(check, "java.lang.StringBuffer")).isFalse();
    assertThat(hasBean(check, "io.github.okeimind.audit.anchor.RenamedAnchorJob")).isFalse();
  }

  private static Boolean hasBean(WorkerStartupCheck check, String className) {
    return ReflectionTestUtils.invokeMethod(check, "hasBean", className);
  }
}
