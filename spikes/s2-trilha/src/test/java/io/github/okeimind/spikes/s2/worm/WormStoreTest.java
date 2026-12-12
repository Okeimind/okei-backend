package io.github.okeimind.spikes.s2.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A estrutura "WORM" recusa sobrescrita e remoção, não deixa objeto parcial e lista versões. */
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
  void conditionalWriteRefusesTheSecondWriteAndKeepsASingleVersion() {
    WormStore worm = new WormStore(dir);
    String versionId = worm.putIfAbsent("checkpoints/test/1", bytes("first"));

    assertThatThrownBy(() -> worm.putIfAbsent("checkpoints/test/1", bytes("second")))
        .isInstanceOf(WormViolationException.class);
    assertThat(worm.versions("checkpoints/test/1"))
        .singleElement()
        .satisfies(version -> {
          assertThat(version.versionId()).isEqualTo(versionId);
          assertThat(new String(version.content(), StandardCharsets.UTF_8)).isEqualTo("first");
        });
    assertThatThrownBy(() -> worm.delete("checkpoints/test/1"))
        .isInstanceOf(WormViolationException.class);
    assertThat(worm.versions("checkpoints/test/2")).isEmpty();
  }

  @Test
  void testPathAppendsVersionsOldestFirstAndTheKeyStillReadsTheFirst() {
    WormStore worm = new WormStore(dir);
    worm.putIfAbsent("checkpoints/test/1", bytes("first"));

    String second = WormTestAccess.appendVersion(worm, "checkpoints/test/1", bytes("second"));
    String third = WormTestAccess.appendVersion(worm, "checkpoints/test/1", bytes("third"));

    assertThat(worm.versions("checkpoints/test/1"))
        .extracting(v -> new String(v.content(), StandardCharsets.UTF_8))
        .containsExactly("first", "second", "third");
    assertThat(worm.versions("checkpoints/test/1"))
        .extracting(WormStore.Version::versionId)
        .doesNotHaveDuplicates()
        .endsWith(second, third);
    assertThat(new String(worm.read("checkpoints/test/1").orElseThrow(), StandardCharsets.UTF_8))
        .isEqualTo("first");
    // As versões não aparecem como chaves na listagem
    assertThat(worm.list("checkpoints")).containsExactly("checkpoints/test/1");
    assertThat(new WormStore(dir).versions("checkpoints/test/1")).hasSize(3);
    assertThatThrownBy(() -> WormTestAccess.appendVersion(worm, "checkpoints/test/2", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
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
    assertThatThrownBy(() -> worm.put(".versions/x", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> worm.put("/abs", bytes("x")))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
