package io.github.okeimind.spikes.s2.anchor;

import io.github.okeimind.spikes.s2.jcs.Jcs;
import io.github.okeimind.spikes.s2.jcs.JsonText;
import io.github.okeimind.spikes.s2.worm.WormStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Checkpoints como objetos da {@link WormStore}, um por id, na chave {@code
 * checkpoints/{ambiente}/{id com 20 dígitos}}.
 *
 * <p>O objeto é a forma JCS de {@code {"checkpoint_hash", "header", "leaves", "tsa_gen_time",
 * "tsa_token"}}, com o cabeçalho de {@link Checkpoint#header()}, as folhas com índice, escopo,
 * {@code seq}, cabeça e prova, e o carimbo em Base64. Não tem dado de tenant: o escopo é um id
 * opaco. Uma linha do banco é igual ao objeto quando a forma JCS dela é igual aos bytes do objeto e
 * ela aponta a chave e a versão do objeto.
 */
public final class CheckpointWorm {

  public static final String PREFIX = "checkpoints";
  private static final Pattern ID = Pattern.compile("[0-9]{20}");

  /** Uma versão do objeto de um checkpoint, lida da WORM. */
  public record StoredVersion(String versionId, byte[] content) {}

  private final WormStore worm;
  private final String environment;

  public CheckpointWorm(WormStore worm, String environment) {
    this.worm = Objects.requireNonNull(worm, "worm");
    this.environment = Objects.requireNonNull(environment, "environment");
  }

  public String key(long id) {
    return PREFIX + "/" + environment + "/" + String.format("%020d", id);
  }

  /**
   * Grava o objeto do checkpoint só se a chave do id não existir.
   *
   * @return o identificador da versão gravada
   * @throws io.github.okeimind.spikes.s2.worm.WormViolationException se a chave já existe
   */
  public String putIfAbsent(Checkpoint checkpoint) {
    return worm.putIfAbsent(key(checkpoint.id()), encode(checkpoint));
  }

  /**
   * Ids das chaves do ambiente, em ordem crescente.
   *
   * @throws IllegalStateException se uma chave do prefixo não tem a forma de um id
   */
  public List<Long> ids() {
    String prefix = PREFIX + "/" + environment;
    List<Long> ids = new ArrayList<>();
    for (String key : worm.list(prefix)) {
      Matcher matcher = ID.matcher(key.substring(prefix.length() + 1));
      if (!matcher.matches()) {
        throw new IllegalStateException("unexpected key under the checkpoint prefix");
      }
      ids.add(Long.parseLong(matcher.group()));
    }
    return List.copyOf(ids);
  }

  public OptionalLong lastId() {
    List<Long> ids = ids();
    return ids.isEmpty() ? OptionalLong.empty() : OptionalLong.of(ids.getLast());
  }

  /** Versões do objeto do id, da mais antiga para a mais nova. */
  public List<StoredVersion> versions(long id) {
    return worm.versions(key(id)).stream()
        .map(v -> new StoredVersion(v.versionId(), v.content()))
        .toList();
  }

  /** O checkpoint da versão mais antiga do id, com a chave e a versão dele. */
  public Checkpoint oldest(long id) {
    List<StoredVersion> versions = versions(id);
    if (versions.isEmpty()) {
      throw new IllegalArgumentException("no checkpoint object for the id");
    }
    StoredVersion oldest = versions.getFirst();
    return decode(oldest.content(), key(id), oldest.versionId());
  }

  /**
   * A linha é igual ao objeto: mesma forma JCS e a chave e a versão do objeto. Compara bytes, sem
   * mostrar nenhum dos dois.
   */
  public boolean matches(Checkpoint row, long id, StoredVersion version) {
    return key(id).equals(row.wormKey())
        && version.versionId().equals(row.wormVersionId())
        && Arrays.equals(encode(row), version.content());
  }

  /** Forma JCS do objeto do checkpoint, sem a chave e a versão. */
  public static byte[] encode(Checkpoint checkpoint) {
    List<Map<String, @Nullable Object>> leaves = new ArrayList<>();
    for (Checkpoint.StoredLeaf stored : checkpoint.leaves()) {
      Map<String, @Nullable Object> leaf = new LinkedHashMap<>();
      leaf.put("hash", stored.leaf().headHash());
      leaf.put("index", stored.index());
      leaf.put("proof", stored.proof());
      leaf.put("scope", stored.leaf().scope());
      leaf.put("seq", stored.leaf().seq());
      leaves.add(leaf);
    }
    Map<String, @Nullable Object> object = new LinkedHashMap<>();
    object.put("checkpoint_hash", checkpoint.checkpointHash());
    object.put("header", checkpoint.header());
    object.put("leaves", leaves);
    object.put("tsa_gen_time", checkpoint.tsaGenTime().toString());
    object.put("tsa_token", Base64.getEncoder().encodeToString(checkpoint.tsaToken()));
    return Jcs.canonicalize(object);
  }

  /** Lê o objeto gravado. */
  @SuppressWarnings("unchecked")
  public static Checkpoint decode(byte[] content, String key, String versionId) {
    Map<String, @Nullable Object> object =
        JsonText.parseObject(new String(content, StandardCharsets.UTF_8));
    Map<String, @Nullable Object> header = (Map<String, @Nullable Object>) object.get("header");
    List<Checkpoint.StoredLeaf> leaves = new ArrayList<>();
    for (Object item : (List<Object>) Objects.requireNonNull(object.get("leaves"))) {
      Map<String, @Nullable Object> leaf = (Map<String, @Nullable Object>) item;
      leaves.add(
          new Checkpoint.StoredLeaf(
              number(leaf.get("index")).intValue(),
              new AnchorLeaf(
                  text(leaf.get("scope")),
                  number(leaf.get("seq")).longValue(),
                  text(leaf.get("hash"))),
              ((List<Object>) Objects.requireNonNull(leaf.get("proof")))
                  .stream().map(CheckpointWorm::text).toList()));
    }
    Objects.requireNonNull(header, "header");
    Object prev = header.get("prev_checkpoint_hash");
    return new Checkpoint(
        number(header.get("id")).longValue(),
        Instant.parse(text(header.get("created_at"))),
        prev == null ? null : text(prev),
        text(header.get("merkle_root")),
        number(header.get("leaf_count")).intValue(),
        text(object.get("checkpoint_hash")),
        Base64.getDecoder().decode(text(object.get("tsa_token"))),
        Instant.parse(text(object.get("tsa_gen_time"))),
        leaves,
        key,
        versionId);
  }

  private static String text(@Nullable Object value) {
    if (!(value instanceof String text)) {
      throw new IllegalArgumentException("expected a JSON string in the checkpoint object");
    }
    return text;
  }

  /** Inteiro do objeto: a leitura trata todo número JSON como double, como a RFC 8785. */
  private static Long number(@Nullable Object value) {
    if (value instanceof Number number) {
      double d = number.doubleValue();
      if (d == Math.rint(d) && Math.abs(d) <= Jcs.MAX_SAFE_INTEGER) {
        return (long) d;
      }
    }
    throw new IllegalArgumentException("expected a JSON integer in the checkpoint object");
  }
}
