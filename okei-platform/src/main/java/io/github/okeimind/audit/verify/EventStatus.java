package io.github.okeimind.audit.verify;

/** Situação de um evento depois da verificação. */
public enum EventStatus {
  /** Cadeia íntegra até o evento, e o evento está coberto por um checkpoint que confere. */
  APPROVED,
  /** Cadeia íntegra até o evento, que é posterior à última folha do escopo. */
  UNANCHORED,
  /** A cadeia quebra no evento ou antes dele, ou o checkpoint que o cobre não confere. */
  FAILED
}
