/**
 * Abertura de PDF recebido de terceiro, com limites de memória e de estrutura ({@code BoundedPdf}).
 * O pacote depende só do JDK e do PDFBox e não registra log, para poder rodar também num processo
 * filho. Guia em {@code docs/dev/pdf-de-terceiro.md}.
 */
@NullMarked
package io.github.okeimind.shared.pdf;

import org.jspecify.annotations.NullMarked;
