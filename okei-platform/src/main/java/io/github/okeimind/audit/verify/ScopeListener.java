package io.github.okeimind.audit.verify;

/** Recebe o resultado de cada escopo verificado, na ordem da verificação. */
@FunctionalInterface
public interface ScopeListener {

  /** Não faz nada com os resultados. */
  ScopeListener NONE = result -> {};

  void onScope(ScopeResult result);
}
