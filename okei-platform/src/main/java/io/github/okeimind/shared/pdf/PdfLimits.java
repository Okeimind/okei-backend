package io.github.okeimind.shared.pdf;

/**
 * Limites da leitura de um PDF. Todos são inclusivos: o valor igual ao limite passa.
 *
 * @param pages páginas, contadas pelo percurso da árvore
 * @param objects objetos indiretos da tabela de referências
 * @param values valores lidos: vetores, dicionários, nomes, números, textos e entradas da tabela de
 *     referências, inclusive as repetidas
 * @param streamBytes bytes decodificados de um fluxo, em cada filtro dele
 * @param totalBytes bytes decodificados de todos os fluxos lidos, somados
 * @param filters filtros encadeados num fluxo
 * @param depth aninhamento de vetores e dicionários, da árvore de páginas e de referências que a
 *     leitura de um objeto precisa seguir
 */
public record PdfLimits(
    int pages, int objects, int values, int streamBytes, long totalBytes, int filters, int depth) {

  public PdfLimits {
    if (pages < 1
        || objects < 1
        || values < 1
        || streamBytes < 1
        || totalBytes < 1
        || filters < 1
        || depth < 1) {
      throw new IllegalArgumentException("PDF limits must be positive");
    }
  }
}
