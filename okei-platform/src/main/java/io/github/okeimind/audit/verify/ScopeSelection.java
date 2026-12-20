package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Escopos que o chamador pede para verificar. A verificação com checkpoints sempre acrescenta os
 * escopos das folhas do ambiente: um escopo apagado por inteiro continua sendo verificado pela
 * folha que ficou no checkpoint, mesmo que o chamador não o peça.
 */
public final class ScopeSelection {

  /** Ordem do escopo opaco, por unidades UTF-16, a mesma das folhas. */
  static final Comparator<AuditScope> ORDER = Comparator.comparing(AuditScope::opaque);

  private final @Nullable List<AuditScope> scopes;

  private ScopeSelection(@Nullable List<AuditScope> scopes) {
    this.scopes = scopes;
  }

  /** Todos os escopos do ambiente visíveis na conexão: cabeças, eventos e folhas. */
  public static ScopeSelection all() {
    return new ScopeSelection(null);
  }

  /** Os escopos dados, sem repetição, mais os das folhas. */
  public static ScopeSelection of(List<AuditScope> scopes) {
    Objects.requireNonNull(scopes, "scopes");
    return new ScopeSelection(scopes.stream().distinct().sorted(ORDER).toList());
  }

  boolean isAll() {
    return scopes == null;
  }

  List<AuditScope> scopes() {
    return scopes == null ? List.of() : scopes;
  }
}
