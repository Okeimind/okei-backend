package io.github.okeimind.privacy;

/**
 * Resultado de uma destruição: a lápide gravada (a primeira, quando já existia), o que cada passo
 * fez agora e se o signatário era conhecido. Sem signatário conhecido, só a lápide é gravada, e o
 * relatório marca o {@code key_ref}.
 */
public record DestructionReport(
    Tombstone tombstone,
    boolean wormWritten,
    boolean mainInserted,
    boolean keyDeleted,
    boolean signerKnown) {}
