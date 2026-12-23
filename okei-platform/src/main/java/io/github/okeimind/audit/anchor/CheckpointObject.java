package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import io.github.okeimind.audit.verify.Merkle;
import io.github.okeimind.shared.Jcs;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Objeto do checkpoint na WORM: a JCS de {@code {checkpoint_hash, header, leaves, tsa_gen_time,
 * tsa_token}}, com o carimbo em Base64 e, por folha, {@code hash}, {@code index}, {@code proof},
 * {@code scope} (opaco, {@code envelope:<id>}) e {@code seq}. Não tem dado de tenant; o {@code
 * environment} do cabeçalho não é dado de tenant.
 *
 * <p>A linha do banco é igual ao objeto quando a forma JCS dela dá os mesmos bytes e ela aponta a
 * chave e o identificador da versão do objeto. A leitura recusa o objeto que não volta aos mesmos
 * bytes, o de outro ambiente ou de outro id, e o que não confere por dentro ({@code
 * checkpoint_hash} do cabeçalho, raiz das folhas, contagem e índices). Nenhuma recusa traz o
 * conteúdo do objeto na mensagem.
 */
final class CheckpointObject {

  private static final Pattern HEX_HASH = Pattern.compile("[0-9a-f]{64}");
  private static final Set<String> OBJECT_FIELDS =
      Set.of("checkpoint_hash", "header", "leaves", "tsa_gen_time", "tsa_token");
  private static final Set<String> HEADER_FIELDS =
      Set.of(
          "created_at", "environment", "id", "leaf_count", "merkle_root", "prev_checkpoint_hash");
  private static final Set<String> LEAF_FIELDS = Set.of("hash", "index", "proof", "scope", "seq");

  /** Objeto da WORM que não é um checkpoint válido do ambiente e do id esperados. */
  static final class InvalidObjectException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InvalidObjectException() {
      super("invalid checkpoint object", null, false, false);
    }
  }

  private CheckpointObject() {}

  /** Bytes do objeto: a JCS do checkpoint, sem a chave e a versão da WORM. */
  static byte[] encode(StoredCheckpoint checkpoint) {
    List<Map<String, @Nullable Object>> leaves = new ArrayList<>();
    for (StoredCheckpoint.StoredLeaf stored : checkpoint.leaves()) {
      Map<String, @Nullable Object> leaf = new LinkedHashMap<>();
      leaf.put("hash", stored.leaf().headHash());
      leaf.put("index", stored.index());
      leaf.put("proof", stored.proof());
      leaf.put("scope", stored.leaf().scope().opaque());
      leaf.put("seq", stored.leaf().seq());
      leaves.add(leaf);
    }
    Map<String, @Nullable Object> object = new LinkedHashMap<>();
    object.put("checkpoint_hash", checkpoint.checkpointHash());
    object.put("header", checkpoint.header().toJson());
    object.put("leaves", leaves);
    object.put("tsa_gen_time", DateTimeFormatter.ISO_INSTANT.format(checkpoint.tsaGenTime()));
    object.put("tsa_token", Base64.getEncoder().encodeToString(checkpoint.tsaToken()));
    return Jcs.canonicalize(object);
  }

  /** A linha é igual ao objeto: mesmos bytes, mesma chave e mesma versão. */
  static boolean matches(StoredCheckpoint row, String key, String versionId, byte[] content) {
    return key.equals(row.wormKey())
        && versionId.equals(row.wormVersionId())
        && Arrays.equals(encode(row), content);
  }

  /**
   * Lê o objeto gravado na chave.
   *
   * @throws InvalidObjectException se o objeto não é o checkpoint {@code id} do ambiente, ou não
   *     confere por dentro
   */
  static StoredCheckpoint decode(
      byte[] content, String environment, long id, String key, String versionId) {
    StoredCheckpoint checkpoint;
    try {
      checkpoint = read(content, key, versionId);
    } catch (InvalidObjectException e) {
      throw e;
    } catch (RuntimeException e) {
      // A mensagem da causa pode trazer um pedaço do objeto: só o resultado sai daqui
      throw new InvalidObjectException();
    }
    CheckpointHeader header = checkpoint.header();
    boolean valid =
        header.environment().equals(environment)
            && header.id() == id
            && (id == 1) == (header.prevCheckpointHash() == null)
            && header.leafCount() == checkpoint.leaves().size()
            && header.hash().equals(checkpoint.checkpointHash())
            && rootOf(checkpoint.leaves()).equals(header.merkleRoot())
            && Arrays.equals(encode(checkpoint), content);
    if (!valid) {
      throw new InvalidObjectException();
    }
    return checkpoint;
  }

  /** Raiz recalculada das folhas, na ordem dos índices. */
  static String rootOf(List<StoredCheckpoint.StoredLeaf> leaves) {
    List<byte[]> hashes = new ArrayList<>(leaves.size());
    for (StoredCheckpoint.StoredLeaf leaf : leaves) {
      hashes.add(leaf.leaf().hash());
    }
    return HexFormat.of().formatHex(Merkle.root(hashes));
  }

  private static StoredCheckpoint read(byte[] content, String key, String versionId) {
    Map<String, @Nullable Object> object =
        object(Jcs.parse(new String(content, StandardCharsets.UTF_8)), OBJECT_FIELDS);
    Map<String, @Nullable Object> header = object(object.get("header"), HEADER_FIELDS);
    Object prev = header.get("prev_checkpoint_hash");
    CheckpointHeader parsedHeader =
        new CheckpointHeader(
            text(header.get("environment")),
            number(header.get("id")),
            Instant.parse(text(header.get("created_at"))),
            Math.toIntExact(number(header.get("leaf_count"))),
            hash(header.get("merkle_root")),
            prev == null ? null : hash(prev));
    List<StoredCheckpoint.StoredLeaf> leaves = new ArrayList<>();
    for (Object item : list(object.get("leaves"))) {
      Map<String, @Nullable Object> leaf = object(item, LEAF_FIELDS);
      int index = Math.toIntExact(number(leaf.get("index")));
      if (index != leaves.size()) {
        throw new InvalidObjectException();
      }
      List<String> proof = new ArrayList<>();
      for (Object sibling : list(leaf.get("proof"))) {
        proof.add(hash(sibling));
      }
      leaves.add(
          new StoredCheckpoint.StoredLeaf(
              index,
              new AnchorLeaf(
                  scope(text(leaf.get("scope"))), number(leaf.get("seq")), hash(leaf.get("hash"))),
              proof));
    }
    return new StoredCheckpoint(
        parsedHeader,
        hash(object.get("checkpoint_hash")),
        Base64.getDecoder().decode(text(object.get("tsa_token"))),
        Instant.parse(text(object.get("tsa_gen_time"))),
        leaves,
        key,
        versionId);
  }

  /** Escopo opaco ({@code tipo:uuid}) de volta ao tipo e ao id. */
  static AuditScope scope(String opaque) {
    int colon = opaque.indexOf(':');
    if (colon < 0) {
      throw new InvalidObjectException();
    }
    AuditScope.Type type = type(opaque.substring(0, colon));
    UUID id = UUID.fromString(opaque.substring(colon + 1));
    if (!opaque.equals(type.value() + ":" + id)) {
      throw new InvalidObjectException();
    }
    return new AuditScope(type, id);
  }

  /** Tipo de escopo pelo valor gravado. */
  static AuditScope.Type type(String value) {
    for (AuditScope.Type type : AuditScope.Type.values()) {
      if (type.value().equals(value)) {
        return type;
      }
    }
    throw new InvalidObjectException();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, @Nullable Object> object(@Nullable Object value, Set<String> fields) {
    if (!(value instanceof Map<?, ?> map) || !map.keySet().equals(fields)) {
      throw new InvalidObjectException();
    }
    return (Map<String, @Nullable Object>) map;
  }

  private static List<?> list(@Nullable Object value) {
    if (!(value instanceof List<?> list)) {
      throw new InvalidObjectException();
    }
    return list;
  }

  private static String text(@Nullable Object value) {
    if (!(value instanceof String text)) {
      throw new InvalidObjectException();
    }
    return text;
  }

  private static String hash(@Nullable Object value) {
    String text = text(value);
    if (!HEX_HASH.matcher(text).matches()) {
      throw new InvalidObjectException();
    }
    return text;
  }

  private static long number(@Nullable Object value) {
    if (!(value instanceof Long number)) {
      throw new InvalidObjectException();
    }
    return number;
  }
}
