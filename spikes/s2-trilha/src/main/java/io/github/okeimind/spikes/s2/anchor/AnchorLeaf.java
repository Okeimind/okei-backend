package io.github.okeimind.spikes.s2.anchor;

import io.github.okeimind.spikes.s2.jcs.Jcs;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Folha do checkpoint: a cabeça de um escopo, {@code (escopo, seq, hash)}.
 *
 * <p>Os dados da folha são a forma JCS do objeto {@code {"hash": "<hex>", "scope": "<escopo>",
 * "seq": <n>}}, em UTF-8. O hash da folha é {@link Merkle#leafHash} desses dados.
 */
public record AnchorLeaf(String scope, long seq, String headHash) {

  public AnchorLeaf {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(headHash, "headHash");
    if (seq < 1) {
      throw new IllegalArgumentException("an anchored head has seq >= 1");
    }
  }

  public byte[] data() {
    Map<String, @Nullable Object> leaf = new LinkedHashMap<>();
    leaf.put("hash", headHash);
    leaf.put("scope", scope);
    leaf.put("seq", seq);
    return Jcs.canonicalize(leaf);
  }

  public byte[] hash() {
    return Merkle.leafHash(data());
  }
}
