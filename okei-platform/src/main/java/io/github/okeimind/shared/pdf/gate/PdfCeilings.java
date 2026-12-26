package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.PdfLimits;

/**
 * Limites do arquivo que quem chama a porta configura. Os tetos de memória e de valores lidos são
 * da própria porta, porque seguram a heap e o tempo de cada abertura.
 *
 * @param pages páginas
 * @param objects objetos indiretos da tabela de referências
 * @param streamBytes bytes decodificados de um fluxo
 * @param totalBytes bytes decodificados de todos os fluxos, somados
 * @param filters filtros encadeados num fluxo
 * @param depth aninhamento
 */
public record PdfCeilings(
    int pages, int objects, int streamBytes, long totalBytes, int filters, int depth) {

  public PdfCeilings {
    limits(pages, objects, 1, 1, streamBytes, totalBytes, filters, depth);
  }

  PdfLimits within(int values, long memory) {
    return limits(pages, objects, values, memory, streamBytes, totalBytes, filters, depth);
  }

  private static PdfLimits limits(
      int pages,
      int objects,
      int values,
      long memory,
      int streamBytes,
      long totalBytes,
      int filters,
      int depth) {
    return new PdfLimits(pages, objects, values, memory, streamBytes, totalBytes, filters, depth);
  }
}
