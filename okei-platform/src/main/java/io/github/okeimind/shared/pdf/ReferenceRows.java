package io.github.okeimind.shared.pdf;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.jspecify.annotations.Nullable;

/**
 * As entradas que uma tabela de referências em fluxo declara, com os números inteiros. O PDFBox
 * corta em 32 bits o tipo, a geração e o índice, e lê com sinal a posição de 64: ele mostraria um
 * objeto que outro leitor não acha. O {@link BoundedPdfParser} compara cada entrada com o que o
 * PDFBox entrega.
 */
final class ReferenceRows implements AutoCloseable {

  /** Bytes de uma entrada, o mesmo teto do PDFBox. */
  private static final int WIDEST_ROW = 20;

  /** Bytes de um campo. Com mais que isso, há leitor que abandona a tabela e mostra a antiga. */
  private static final int WIDEST_FIELD = 8;

  /**
   * Uma entrada. {@code place} é a posição no arquivo ou, negativo, o número do fluxo de objetos;
   * zero é o número livre. {@code index} é o lugar no fluxo de objetos, ou -1 fora dele.
   */
  record Row(long number, long generation, long place, long index) {
    boolean isFree() {
      return place == 0;
    }
  }

  private final InputStream rows;
  private final @Nullable COSArray index;
  private final int typeWidth;
  private final int thirdAt;
  private final byte[] row;
  private int range;
  private long next;
  private long end;

  /** Só depois de {@link #requireCoherent}, que confere o tamanho da linha reservada aqui. */
  ReferenceRows(COSStream table) throws IOException {
    COSArray widths = table.getCOSArray(COSName.W);
    this.typeWidth = widths.getInt(0);
    this.thirdAt = typeWidth + widths.getInt(1);
    this.row = new byte[(int) rowOf(widths)];
    this.index = table.getCOSArray(COSName.INDEX);
    this.end = index == null ? table.getInt(COSName.SIZE) : 0;
    this.rows = new BufferedInputStream(table.createInputStream());
  }

  /**
   * Os números do dicionário cabem entre si e no arquivo. A largura do segundo campo, que diz onde
   * está o objeto, é obrigatória: sem byte por entrada, a quantidade viria só do {@code /Index}.
   */
  static void requireCoherent(COSStream table, long fileLength) {
    COSArray widths = table.getCOSArray(COSName.W);
    if (widths == null
        || widths.size() != 3
        || widths.getInt(1) < 1
        || rowOf(widths) > WIDEST_ROW) {
      throw malformed();
    }
    long size = wholeNumber(table.getDictionaryObject(COSName.SIZE));
    COSArray index = table.getCOSArray(COSName.INDEX);
    if (index == null) {
      return;
    }
    long counted = 0;
    for (int i = 0; i + 1 < index.size(); i += 2) {
      long first = wholeNumber(index.get(i));
      long count = wholeNumber(index.get(i + 1));
      counted += count;
      if (first + count > size || (count == 0 && i > 0)) {
        throw malformed();
      }
      if (counted > fileLength) {
        throw ValueBudget.exceeded();
      }
    }
  }

  private static long rowOf(COSArray widths) {
    long row = 0;
    for (int i = 0; i < widths.size(); i++) {
      int width = wholeNumber(widths.get(i));
      if (width > WIDEST_FIELD) {
        throw malformed();
      }
      row += width;
    }
    return row;
  }

  /** Um inteiro que cabe em 31 bits. O PDFBox corta alguns números maiores e outros não. */
  static int wholeNumber(@Nullable COSBase value) {
    if (value instanceof COSInteger number
        && number.longValue() >= 0
        && number.longValue() <= Integer.MAX_VALUE) {
      return number.intValue();
    }
    throw malformed();
  }

  /** A entrada seguinte, ou nulo no fim. Faltar uma das que o dicionário conta recusa o arquivo. */
  @Nullable Row next() throws IOException {
    while (next == end) {
      if (index == null || range + 1 >= index.size()) {
        return null;
      }
      next = index.getInt(range);
      end = next + index.getInt(range + 1);
      range += 2;
    }
    if (rows.readNBytes(row, 0, row.length) < row.length) {
      throw malformed();
    }
    long number = next++;
    long type = typeWidth == 0 ? 1 : field(0, typeWidth);
    if (type > 2) {
      throw malformed();
    }
    if (type == 0) {
      return new Row(number, 0, 0, -1);
    }
    long second = field(typeWidth, thirdAt);
    long third = field(thirdAt, row.length);
    return type == 1 ? new Row(number, third, second, -1) : new Row(number, 0, -second, third);
  }

  private long field(int from, int to) {
    long value = 0;
    for (int i = from; i < to; i++) {
      if (value > Long.MAX_VALUE >> 8) {
        throw malformed();
      }
      value = value << 8 | row[i] & 0xff;
    }
    return value;
  }

  private static PdfRefusedException malformed() {
    return new PdfRefusedException(PdfRefusal.MALFORMED);
  }

  @Override
  public void close() throws IOException {
    rows.close();
  }
}
