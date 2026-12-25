package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/** A lista fechada dos nomes de {@code okei.environment}. */
class DeploymentEnvironmentTest {

  @Test
  void theListIsFixed() {
    assertThat(Arrays.stream(DeploymentEnvironment.values()).map(DeploymentEnvironment::value))
        .containsExactly("local", "test", "integration", "staging", "production");
  }

  @ParameterizedTest
  @EnumSource(DeploymentEnvironment.class)
  void eachNameIsReadFromTheProperty(DeploymentEnvironment expected) {
    var environment = new MockEnvironment().withProperty("okei.environment", expected.value());

    assertThat(DeploymentEnvironment.of(environment)).contains(expected);
  }

  @Test
  void theAbsentOrBlankPropertyIsNoEnvironment() {
    assertThat(DeploymentEnvironment.of(new MockEnvironment())).isEmpty();
    assertThat(DeploymentEnvironment.of("")).isEmpty();
    assertThat(DeploymentEnvironment.of(" \t")).isEmpty();
  }

  @ParameterizedTest(name = "[{0}]")
  @ValueSource(
      strings = {
        "INTEGRATION",
        "Integration",
        "integration ",
        " integration",
        " integration ",
        "integration\t",
        "integration\n",
        "\nintegration",
        "integration\u00a0",
        "integration-2",
        "integration,production",
        "Local",
        "test ",
        "PRODUCTION",
        "prod",
        "sandbox",
        "canary"
      })
  void anyOtherTextIsRefusedAndNotRepeated(String value) {
    var environment = new MockEnvironment().withProperty("okei.environment", value);

    assertThatThrownBy(() -> DeploymentEnvironment.of(environment))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Refusing to start: okei.environment must be exactly one of local, test, integration,"
                + " staging, production, in lower case and without spaces.");
  }
}
