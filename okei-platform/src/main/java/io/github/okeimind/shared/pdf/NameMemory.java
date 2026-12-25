package io.github.okeimind.shared.pdf;

import java.time.Duration;

/**
 * Memória dos nomes lidos, no processo inteiro.
 *
 * @param openDocuments documentos abertos
 * @param retainedBytes teto do que os nomes lidos ainda ocupam; volta a zero na limpeza, e um valor
 *     que só cresce mostra um documento que não fecha
 * @param cleanups limpezas feitas
 * @param waits aberturas que esperaram a limpeza, com ou sem sucesso
 * @param waited quanto elas esperaram, somado
 */
public record NameMemory(
    int openDocuments, long retainedBytes, long cleanups, long waits, Duration waited) {}
