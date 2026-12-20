package io.github.okeimind.audit.verify;

import io.github.okeimind.shared.Jcs;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Cabeçalho de um checkpoint da âncora: o que a TSA carimba.
 *
 * <pre>{@code
 * {"created_at": "2026-12-19T10:00:00.123456Z", "environment": "production", "id": 7,
 *  "leaf_count": 3, "merkle_root": "<hex>", "prev_checkpoint_hash": "<hex>" | null}
 * }</pre>
 *
 * <p>{@code checkpoint_hash = SHA-256(JCS(cabeçalho))}, em hexadecimal minúsculo, e o carimbo é
 * pedido sobre esses 32 bytes. O ambiente entra no cabeçalho porque cada ambiente tem a própria
 * cadeia de checkpoints e os ids se repetem entre elas. {@code created_at} sai em ISO-8601 UTC, sem
 * fração quando o instante cai no segundo inteiro, com 3 dígitos quando cai no milissegundo e com 6
 * nos demais casos ({@link DateTimeFormatter#ISO_INSTANT}); o instante precisa estar em
 * microssegundos inteiros, a precisão do {@code timestamptz}.
 *
 * @param prevCheckpointHash {@code checkpoint_hash} do anterior do mesmo ambiente, nulo só no
 *     primeiro
 */
public record CheckpointHeader(
    String environment,
    long id,
    Instant createdAt,
    int leafCount,
    String merkleRoot,
    @Nullable String prevCheckpointHash) {

  public CheckpointHeader {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(merkleRoot, "merkleRoot");
    if (createdAt.getNano() % 1_000 != 0) {
      throw new IllegalArgumentException("created_at must have whole microseconds");
    }
  }

  /** {@code created_at} como entra no cabeçalho. */
  public static String formatCreatedAt(Instant createdAt) {
    return DateTimeFormatter.ISO_INSTANT.format(createdAt);
  }

  /** O cabeçalho como objeto JSON pronto para a JCS. */
  public Map<String, @Nullable Object> toJson() {
    Map<String, @Nullable Object> header = new LinkedHashMap<>();
    header.put("created_at", formatCreatedAt(createdAt));
    header.put("environment", environment);
    header.put("id", id);
    header.put("leaf_count", leafCount);
    header.put("merkle_root", merkleRoot);
    header.put("prev_checkpoint_hash", prevCheckpointHash);
    return header;
  }

  /** Texto canônico do cabeçalho. */
  public String canonicalText() {
    return Jcs.canonicalString(toJson());
  }

  /** {@code checkpoint_hash}: {@code SHA-256(JCS(cabeçalho))} em hexadecimal. */
  public String hash() {
    return HexFormat.of().formatHex(Merkle.sha256().digest(Jcs.canonicalize(toJson())));
  }
}
