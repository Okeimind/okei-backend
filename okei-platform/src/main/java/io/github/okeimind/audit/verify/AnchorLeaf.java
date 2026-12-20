package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.Jcs;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Folha de um checkpoint: a cabeça de um escopo, {@code (escopo, seq, hash)}, sem dado de tenant.
 *
 * <p>Os dados da folha são a JCS, em UTF-8, de {@code
 * {"hash":"<hex>","scope":"<escopo>","seq":<n>}}, com o escopo na forma opaca ({@code
 * envelope:<id>}). O hash da folha é {@link Merkle#leafHash} desses dados. Num checkpoint, as
 * folhas ficam em ordem de escopo, pela comparação de unidades UTF-16 da JCS ({@link #BY_SCOPE}), e
 * cada escopo aparece uma vez.
 */
public record AnchorLeaf(AuditScope scope, long seq, String headHash) {

  /** Ordem das folhas no checkpoint: o escopo opaco comparado por unidades UTF-16. */
  public static final Comparator<AnchorLeaf> BY_SCOPE =
      Comparator.comparing(leaf -> leaf.scope().opaque());

  public AnchorLeaf {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(headHash, "headHash");
    if (seq < 1) {
      throw new IllegalArgumentException("an anchored head has seq >= 1");
    }
  }

  /** Dados da folha: a JCS de {@code {hash, scope, seq}}. */
  public byte[] data() {
    Map<String, @Nullable Object> leaf = new LinkedHashMap<>();
    leaf.put("hash", headHash);
    leaf.put("scope", scope.opaque());
    leaf.put("seq", seq);
    return Jcs.canonicalize(leaf);
  }

  /** Hash da folha na árvore. */
  public byte[] hash() {
    return Merkle.leafHash(data());
  }

  /** As folhas em ordem de escopo, como entram na árvore. */
  public static List<AnchorLeaf> sorted(List<AnchorLeaf> leaves) {
    return leaves.stream().sorted(BY_SCOPE).toList();
  }
}
