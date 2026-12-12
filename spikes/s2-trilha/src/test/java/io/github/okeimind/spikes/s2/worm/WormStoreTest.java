package io.github.okeimind.spikes.s2.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A estrutura "WORM" recusa sobrescrita e remoção e não deixa objeto parcial. */
class WormStoreTest {

  @TempDir Path dir;

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void writesOnceAndReadsBack() {
    WormStore worm = new WormStore(dir);
    worm.put("tombstones/a.json", bytes("first"));

    assertThat(worm.exists("tombstones/a.json")).isTrue();
    assertThat(worm.read("tombstones/a.json"))
        .hasValueSatisfying(
            content -> assertThat(new String(content, StandardCharsets.UTF_8)).isEqualTo("first"));
    assertThat(worm.read("tombstones/b.json")).isEmpty();
  }

  @Test
  void refusesOverwriteAndKeepsTheFirstContent() {
    WormStore worm = new WormStore(dir);
    worm.put("tombstones/a.json", bytes("first"));

    assertThatThrownBy(() -> worm.put("tombstones/a.json", bytes("second")))
        .isInstanceOf(WormViolationException.class);
    assertThat(new String(worm.read("tombstones/a.json").orElseThrow(), StandardCharsets.UTF_8))
        .isEqualTo("first");
  }

  @Test
  void refusesDelete() {
    WormStore worm = new WormStore(dir);
    worm.put("tombstones/a.json", bytes("first"));

    assertThatThrownBy(() -> worm.delete("tombstones/a.json"))
        .isInstanceOf(WormViolationException.class);
    assertThat(worm.exists("tombstones/a.json")).isTrue();
  }

  @Test
  void anotherInstanceOverTheSameDirectorySeesTheObjectsAndAlsoRefusesOverwrite() {
    new WormStore(dir).put("tombstones/a.json", bytes("first"));
    WormStore reopened = new WormStore(dir);

    assertThat(reopened.list("tombstones")).containsExactly("tombstones/a.json");
    assertThatThrownBy(() -> reopened.put("tombstones/a.json", bytes("second")))
        .isInstanceOf(WormViolationException.class);
  }

  @Test
  void listsOnlyTheObjectsUnderThePrefixAndNoTemporaryFile() {
    WormStore worm = new WormStore(dir);
    worm.put("tombstones/b.json", bytes("b"));
    worm.put("tombstones/a.json", bytes("a"));
    worm.put("checkpoints/1.json", bytes("c"));

    assertThat(worm.list("tombstones")).containsExactly("tombstones/a.json", "tombstones/b.json");
    assertThat(worm.list("missing")).isEmpty();
  }

  @Test
  void refusesKeysThatLeaveTheDirectory() {
    WormStore worm = new WormStore(dir);
    assertThatThrownBy(() -> worm.put("../outside.json", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> worm.put("tombstones/../../x", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> worm.put(".incoming/x", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> worm.put("/abs", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
