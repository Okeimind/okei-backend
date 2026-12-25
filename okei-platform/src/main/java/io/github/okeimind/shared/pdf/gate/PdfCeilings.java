package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.PdfLimits;

/**
 * Limites do arquivo que quem chama a porta configura. O teto de valores lidos é da própria porta,
 * porque é ele que segura a memória de cada abertura.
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
    limits(pages, objects, 1, streamBytes, totalBytes, filters, depth);
  }

  PdfLimits withValues(int values) {
    return limits(pages, objects, values, streamBytes, totalBytes, filters, depth);
  }

  private static PdfLimits limits(
      int pages,
      int objects,
      int values,
      int streamBytes,
      long totalBytes,
      int filters,
      int depth) {
    return new PdfLimits(pages, objects, values, streamBytes, totalBytes, filters, depth);
  }
}
