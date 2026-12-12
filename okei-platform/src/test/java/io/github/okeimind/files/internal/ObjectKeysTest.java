package io.github.okeimind.files.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ObjectKeysTest {

  @Test
  void acceptsKeysMadeOfOpaqueIdentifiers() {
    String key =
        "production/"
            + UUID.randomUUID()
            + "/"
            + UUID.randomUUID()
            + "/"
            + UUID.randomUUID()
            + "/original.pdf";

    assertThat(ObjectKeys.requireValid(key)).isEqualTo(key);
    assertThat(ObjectKeys.requireValid("a".repeat(ObjectKeys.MAX_LENGTH)))
        .hasSize(ObjectKeys.MAX_LENGTH);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "/leading",
        "trailing/",
        "double//slash",
        "dot/./segment",
        "dot/../segment",
        "with space",
        "pessoa@example.com",
        "acentuação",
        "query?x=1",
        "back\\slash"
      })
  void rejectsKeysOutsideTheFormat(String key) {
    assertThatThrownBy(() -> ObjectKeys.requireValid(key))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void errorMessageDoesNotRepeatTheKey() {
    assertThatThrownBy(() -> ObjectKeys.requireValid("pessoa@example.com"))
        .isInstanceOf(IllegalArgumentException.class)
        .message()
        .doesNotContain("pessoa");
  }

  @Test
  void rejectsKeysLongerThanTheLimit() {
    assertThatThrownBy(() -> ObjectKeys.requireValid("a".repeat(ObjectKeys.MAX_LENGTH + 1)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
