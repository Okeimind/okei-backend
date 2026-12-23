package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.shared.Jcs;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Leitura do objeto do checkpoint e da listagem da WORM: cada recusa do {@code
 * CheckpointObject.decode} e cada chave fora do formato no prefixo do ambiente, uma por teste, com
 * a recusa sem o conteúdo do objeto na mensagem.
 */
class CheckpointObjectTest {

  private static final Instant AT = Instant.parse("2026-12-19T10:00:00.123456Z");
  private static final String KEY_1 = CheckpointWorm.key("production", 1);
  private static final String KEY_2 = CheckpointWorm.key("production", 2);

  private static StoredCheckpoint first() {
    StoredCheckpoint built =
        Checkpointer.build(
            "production", List.of(UnitRig.head("a", 1), UnitRig.head("b", 2)), null, AT);
    return withToken(built, new byte[] {1, 2, 3}).withWorm(KEY_1, "1");
  }

  private static StoredCheckpoint second() {
    StoredCheckpoint built =
        Checkpointer.build(
            "production", List.of(UnitRig.head("c", 1)), first(), AT.plusSeconds(300));
    return withToken(built, new byte[] {4, 5}).withWorm(KEY_2, "1");
  }

  private static StoredCheckpoint withToken(StoredCheckpoint checkpoint, byte[] token) {
    return new StoredCheckpoint(
        checkpoint.header(),
        checkpoint.checkpointHash(),
        token,
        checkpoint.header().createdAt(),
        checkpoint.leaves(),
        checkpoint.wormKey(),
        checkpoint.wormVersionId());
  }

  @Test
  void validObjectIsReadBackToTheSameCheckpoint() {
    for (StoredCheckpoint checkpoint : List.of(first(), second())) {
      byte[] content = CheckpointObject.encode(checkpoint);
      StoredCheckpoint read =
          CheckpointObject.decode(
              content, "production", checkpoint.id(), checkpoint.wormKey(), "1");
      assertThat(read).isEqualTo(checkpoint);
      assertThat(CheckpointObject.matches(read, checkpoint.wormKey(), "1", content)).isTrue();
    }
  }

  @Test
  void objectOfAnotherEnvironmentOrAnotherIdIsRefused() {
    byte[] content = CheckpointObject.encode(first());
    assertRefused(content, "sandbox", 1);
    assertRefused(content, "production", 2);
  }

  @Test
  void bytesThatAreNotTheCanonicalFormAreRefused() {
    String text = new String(CheckpointObject.encode(first()), StandardCharsets.UTF_8);
    assertRefused(text.replaceFirst("\\{", "{ ").getBytes(StandardCharsets.UTF_8), "production", 1);
    assertRefused((text + "\n").getBytes(StandardCharsets.UTF_8), "production", 1);
    assertRefused("not json".getBytes(StandardCharsets.UTF_8), "production", 1);
    assertRefused(new byte[] {(byte) 0xff, '{', '}'}, "production", 1);
  }

  @Test
  void missingOrExtraFieldIsRefused() {
    assertRefused(edited(first(), o -> o.remove("tsa_gen_time")), "production", 1);
    assertRefused(edited(first(), o -> o.put("worm_key", KEY_1)), "production", 1);
    assertRefused(edited(first(), o -> header(o).put("extra", 1L)), "production", 1);
    assertRefused(edited(first(), o -> leaf(o, 0).remove("proof")), "production", 1);
  }

  @Test
  void checkpointHashThatIsNotTheOneOfTheHeaderIsRefused() {
    assertRefused(edited(first(), o -> o.put("checkpoint_hash", "ab".repeat(32))), "production", 1);
  }

  /** O cabeçalho e o {@code checkpoint_hash} conferem entre si, mas não com as folhas. */
  @Test
  void rootOrLeafCountThatDoesNotMatchTheLeavesIsRefused() {
    assertRefused(consistent(first(), h -> h.put("merkle_root", "cd".repeat(32))), "production", 1);
    assertRefused(consistent(first(), h -> h.put("leaf_count", 3L)), "production", 1);
  }

  @Test
  void previousHashOnTheFirstOrMissingOnTheNextIsRefused() {
    assertRefused(
        consistent(first(), h -> h.put("prev_checkpoint_hash", "ef".repeat(32))), "production", 1);
    assertRefused(consistent(second(), h -> h.put("prev_checkpoint_hash", null)), "production", 2);
  }

  @Test
  void leafOutOfOrderOrWithAFieldOutOfItsFormatIsRefused() {
    assertRefused(edited(first(), o -> leaf(o, 0).put("index", 1L)), "production", 1);
    assertRefused(
        edited(first(), o -> leaf(o, 0).put("scope", "envelope:not-a-uuid")), "production", 1);
    assertRefused(
        edited(first(), o -> leaf(o, 0).put("scope", "folder:" + id(o))), "production", 1);
    assertRefused(edited(first(), o -> leaf(o, 0).put("hash", "XY".repeat(32))), "production", 1);
    assertRefused(edited(first(), o -> leaf(o, 0).put("seq", "1")), "production", 1);
    assertRefused(edited(first(), o -> leaf(o, 0).put("seq", 1.5)), "production", 1);
    assertRefused(edited(first(), o -> o.put("tsa_token", "%%%")), "production", 1);
  }

  // Listagem da WORM

  @ParameterizedTest
  @ValueSource(
      strings = {
        "checkpoints/production/abc",
        "checkpoints/production/00000000000000000000",
        "checkpoints/production/1",
        "checkpoints/production/000000000000000000001",
        "checkpoints/production/00000000000000000001/x"
      })
  void keyOutOfTheFormatUnderThePrefixMarksTheListingInvalid(String key) {
    UnitRig rig = new UnitRig(AT);
    rig.worm.putIfAbsent(CheckpointWorm.key("production", 1), new byte[] {1});
    rig.worm.putIfAbsent(key, new byte[] {1});
    CheckpointWorm worm = new CheckpointWorm(rig.worm);

    CheckpointWorm.Listing listing = worm.last("production");

    assertThat(listing.invalidKey()).isTrue();
    assertThat(listing.lastId()).hasValue(1);
    assertThat(worm.last("sandbox").invalidKey()).isFalse();
  }

  @Test
  void listingWithOnlyValidKeysGivesTheHighestId() {
    UnitRig rig = new UnitRig(AT);
    for (long id : List.of(3L, 1L, 2L)) {
      rig.worm.putIfAbsent(CheckpointWorm.key("production", id), new byte[] {1});
    }
    CheckpointWorm.Listing listing = new CheckpointWorm(rig.worm).last("production");
    assertThat(listing.invalidKey()).isFalse();
    assertThat(listing.lastId()).hasValue(3);
  }

  /** Uma chave fora do formato no prefixo, sozinha ou junto de chaves válidas, para o job. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void keyOutOfTheFormatHaltsTheRoundWithWormObjectInvalid(boolean withValidCheckpoint) {
    UnitRig rig = new UnitRig(AT);
    rig.store.heads("production", List.of(UnitRig.head("a", 1)));
    Checkpointer checkpointer = rig.checkpointer();
    if (withValidCheckpoint) {
      assertThat(checkpointer.run("production").outcome()).isEqualTo(Outcome.WRITTEN);
    }
    rig.worm.putIfAbsent("checkpoints/production/zzzz", new byte[] {1});
    rig.clock.advance(java.time.Duration.ofHours(1));

    Round round = checkpointer.run("production");

    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.haltReason()).isEqualTo(HaltReason.WORM_OBJECT_INVALID);
    assertThat(rig.store.halts.get("production"))
        .singleElement()
        .satisfies(halt -> assertThat(halt.reason()).isEqualTo(HaltReason.WORM_OBJECT_INVALID));
    assertThat(rig.timestamps.digests).hasSize(withValidCheckpoint ? 1 : 0);
  }

  // Apoio

  private static void assertRefused(byte[] content, String environment, long id) {
    String key = CheckpointWorm.key(environment, id);
    assertThatThrownBy(() -> CheckpointObject.decode(content, environment, id, key, "1"))
        .isInstanceOf(CheckpointObject.InvalidObjectException.class)
        .hasMessage("invalid checkpoint object")
        .hasNoCause();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, @Nullable Object> parse(StoredCheckpoint checkpoint) {
    return (Map<String, @Nullable Object>)
        Jcs.parse(new String(CheckpointObject.encode(checkpoint), StandardCharsets.UTF_8));
  }

  /** O objeto canônico com a edição aplicada, ainda em forma JCS. */
  private static byte[] edited(
      StoredCheckpoint checkpoint, Consumer<Map<String, @Nullable Object>> edit) {
    Map<String, @Nullable Object> object = new LinkedHashMap<>(parse(checkpoint));
    object.put("header", new LinkedHashMap<>(header(object)));
    List<Object> leaves = new ArrayList<>();
    for (Object leaf : (List<?>) object.get("leaves")) {
      leaves.add(new LinkedHashMap<>((Map<?, ?>) leaf));
    }
    object.put("leaves", leaves);
    edit.accept(object);
    return Jcs.canonicalize(object);
  }

  /** Edição do cabeçalho com o {@code checkpoint_hash} recalculado para o cabeçalho novo. */
  private static byte[] consistent(
      StoredCheckpoint checkpoint, Consumer<Map<String, @Nullable Object>> edit) {
    return edited(
        checkpoint,
        object -> {
          Map<String, @Nullable Object> header = header(object);
          edit.accept(header);
          byte[] digest = Checkpointer.sha256(Jcs.canonicalize(header));
          object.put("checkpoint_hash", HexFormat.of().formatHex(digest));
        });
  }

  @SuppressWarnings("unchecked")
  private static Map<String, @Nullable Object> header(Map<String, @Nullable Object> object) {
    return (Map<String, @Nullable Object>) object.get("header");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, @Nullable Object> leaf(Map<String, @Nullable Object> object, int i) {
    return (Map<String, @Nullable Object>) ((List<Object>) object.get("leaves")).get(i);
  }

  private static String id(Map<String, @Nullable Object> object) {
    String scope = (String) leaf(object, 0).get("scope");
    return scope.substring(scope.indexOf(':') + 1);
  }
}
