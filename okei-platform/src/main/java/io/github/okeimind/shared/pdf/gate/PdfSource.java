package io.github.okeimind.shared.pdf.gate;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Bytes de um PDF, lidos por deslocamento. O conteúdo inteiro nunca é exposto como vetor: um
 * arquivo de 25 MiB por leitura esgotaria a memória. Há duas implementações e nenhuma outra, o
 * arquivo temporário e a memória; quem escolhe é o {@link PdfIntake}.
 */
public sealed interface PdfSource permits OwnedPdfSource {

  long size();

  /**
   * Preenche {@code target} com o trecho que começa em {@code position}.
   *
   * @throws IndexOutOfBoundsException se o trecho não couber no arquivo; nada é lido
   * @throws IOException se a leitura falhar
   */
  void read(long position, ByteBuffer target) throws IOException;
}
