package io.github.okeimind.shared.pdf.gate;

import java.io.Closeable;

/** Fonte com dono: fechar apaga o conteúdo. */
sealed interface OwnedPdfSource extends PdfSource, Closeable
    permits TempFilePdfSource, InMemoryPdfSource {}
