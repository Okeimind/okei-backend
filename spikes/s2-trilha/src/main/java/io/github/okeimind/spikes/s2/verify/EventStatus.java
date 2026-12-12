package io.github.okeimind.spikes.s2.verify;

/** Situação de um evento depois da verificação. */
public enum EventStatus {
  /** Cadeia íntegra até o evento, e o evento está coberto por um checkpoint que confere. */
  VERIFIED,
  /** Cadeia íntegra até o evento, que é posterior ao último checkpoint do escopo. */
  UNANCHORED,
  /** A cadeia quebra no evento ou antes dele, ou o checkpoint que o cobre não confere. */
  FAILED
}
