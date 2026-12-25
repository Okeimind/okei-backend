package io.github.okeimind.shared.pdf;

/**
 * Memória dos nomes lidos, no processo inteiro.
 *
 * @param openDocuments documentos abertos
 * @param retainedBytes teto do que os nomes lidos ainda ocupam; volta a zero na limpeza, e um valor
 *     que só cresce mostra um documento que não fecha
 * @param cleanups limpezas feitas
 */
public record NameMemory(int openDocuments, long retainedBytes, long cleanups) {}
