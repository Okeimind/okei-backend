package io.github.okeimind.envelopes.state;

import java.util.Set;

/**
 * Efeito em cascata de um estado final sem conclusão do envelope: os signatários nos estados de
 * {@code signersFrom} vão a {@code signerTarget}, e os documentos nos estados de {@code
 * documentsFrom} vão a {@code documentTarget}. A máquina só declara a regra; quem muda o estado do
 * envelope grava a cascata na mesma transação.
 */
public record EnvelopeCascade(
    Set<SignerStatus> signersFrom,
    SignerStatus signerTarget,
    Set<DocumentStatus> documentsFrom,
    DocumentStatus documentTarget) {

  public EnvelopeCascade {
    signersFrom = Set.copyOf(signersFrom);
    documentsFrom = Set.copyOf(documentsFrom);
  }
}
