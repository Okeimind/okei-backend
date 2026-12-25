package io.github.okeimind.shared.pdf;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSDocument;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.io.RandomAccessInputStream;
import org.apache.pdfbox.io.RandomAccessOutputStream;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadWriteBuffer;
import org.apache.pdfbox.io.RandomAccessStreamCache.StreamCacheCreateFunction;
import org.apache.pdfbox.pdfparser.PDFObjectStreamParser;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdfparser.XrefTrailerResolver;
import org.jspecify.annotations.Nullable;

/**
 * Parser do PDFBox com {@link PdfLimits}. O PDFBox descomprime a tabela de referências e os fluxos
 * de objetos direto no heap, fora do cache limitado, e reserva a linha do preditor pelo valor
 * escrito no arquivo. Por isso cada fluxo é decodificado aqui antes, com a saída contada e
 * descartada, e só depois é entregue à biblioteca.
 *
 * <p>A proteção usa métodos {@code protected} do PDFBox. O {@code PdfBoxExtensionPointsTest}
 * confere que a biblioteca continua a chamá-los e quebra se a versão mudar.
 */
final class BoundedPdfParser extends PDFParser {

  /** Filtros de uso geral, os únicos aceitos na tabela de referências e nos fluxos de objetos. */
  private static final Set<COSName> GENERAL_FILTERS =
      Set.of(
          COSName.FLATE_DECODE,
          COSName.FLATE_DECODE_ABBREVIATION,
          COSName.LZW_DECODE,
          COSName.LZW_DECODE_ABBREVIATION,
          COSName.ASCII85_DECODE,
          COSName.ASCII85_DECODE_ABBREVIATION,
          COSName.ASCII_HEX_DECODE,
          COSName.ASCII_HEX_DECODE_ABBREVIATION,
          COSName.RUN_LENGTH_DECODE,
          COSName.RUN_LENGTH_DECODE_ABBREVIATION);

  /** Filtros de imagem: não são decodificados aqui e só podem ser o último do fluxo. */
  private static final Set<COSName> IMAGE_FILTERS =
      Set.of(
          COSName.DCT_DECODE,
          COSName.DCT_DECODE_ABBREVIATION,
          COSName.CCITTFAX_DECODE,
          COSName.CCITTFAX_DECODE_ABBREVIATION,
          COSName.JPX_DECODE,
          COSName.JBIG2_DECODE);

  private final PdfLimits limits;
  private final Set<COSObjectKey> objects = new HashSet<>();
  private final Map<Long, Map<COSObjectKey, @Nullable COSBase>> objectStreams = new HashMap<>();
  private long values;
  private long decoded;
  private int nesting;
  private int resolving;

  BoundedPdfParser(RandomAccessRead content, PdfLimits limits, StreamCacheCreateFunction cache)
      throws IOException {
    super(content, "", null, null, cache);
    this.limits = limits;
    this.xrefTrailerResolver = new CountingResolver();
  }

  // Quantidade de objetos e de valores

  /** Conta as entradas antes de guardá-las. Cobre a tabela em texto e a em fluxo. */
  private final class CountingResolver extends XrefTrailerResolver {
    @Override
    public void setXRef(COSObjectKey key, long offset) {
      countValue();
      if (objects.add(key) && objects.size() > limits.objects()) {
        throw exceeded();
      }
      super.setXRef(key, offset);
    }
  }

  private void countValue() {
    values++;
    if (values > limits.values()) {
      throw exceeded();
    }
    requireNotInterrupted();
  }

  private static void requireNotInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw new PdfRefusedException(PdfRefusal.INTERRUPTED);
    }
  }

  private static PdfRefusedException exceeded() {
    return new PdfRefusedException(PdfRefusal.LIMIT_EXCEEDED);
  }

  private static PdfRefusedException malformed() {
    return new PdfRefusedException(PdfRefusal.MALFORMED);
  }

  private void enter() {
    nesting++;
    if (nesting > limits.depth()) {
      throw exceeded();
    }
  }

  @Override
  protected COSBase parseDirObject() throws IOException {
    countValue();
    return super.parseDirObject();
  }

  @Override
  protected COSName parseCOSName() throws IOException {
    countValue();
    long start = source.getPosition();
    COSName name = super.parseCOSName();
    ParsedNames.SHARED.read(1, source.getPosition() - start);
    return name;
  }

  @Override
  protected COSArray parseCOSArray() throws IOException {
    enter();
    try {
      return super.parseCOSArray();
    } finally {
      nesting--;
    }
  }

  @Override
  protected COSDictionary parseCOSDictionary(boolean isDirect) throws IOException {
    enter();
    try {
      return super.parseCOSDictionary(isDirect);
    } finally {
      nesting--;
    }
  }

  // Leitura de objeto

  /**
   * Toda leitura de objeto indireto passa por aqui, na abertura ou depois dela. O erro sai como
   * recusa: o PDFBox trocaria a {@link IOException} por um objeto nulo, e o objeto quebrado
   * passaria despercebido.
   */
  @Override
  protected synchronized COSBase parseObjectDynamically(
      COSObjectKey key, boolean requireExistingNotCompressedObj) throws IOException {
    resolving++;
    int outerNesting = nesting;
    nesting = 0;
    try {
      if (resolving > limits.depth()) {
        throw exceeded();
      }
      return super.parseObjectDynamically(key, requireExistingNotCompressedObj);
    } catch (PdfRefusedException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw malformed();
    } finally {
      nesting = outerNesting;
      resolving--;
    }
  }

  /**
   * Lê o fluxo de objetos inteiro com o mesmo contador. O parser que a biblioteca usaria aqui é de
   * outra classe e não passaria pelos métodos acima.
   */
  @Override
  protected @Nullable COSBase parseObjectStreamObject(long number, COSObjectKey key)
      throws IOException {
    Map<COSObjectKey, @Nullable COSBase> content = objectStreams.get(number);
    if (content == null) {
      COSBase container = document.getObjectFromPool(getObjectKey(number, 0)).getObject();
      if (!(container instanceof COSStream stream)
          || !GENERAL_FILTERS.containsAll(filtersOf(stream))) {
        throw malformed();
      }
      content = new ObjectStreamParser(stream, document).parseAllObjects();
      objectStreams.put(number, content);
    }
    return content.remove(key);
  }

  private final class ObjectStreamParser extends PDFObjectStreamParser {

    ObjectStreamParser(COSStream stream, COSDocument document) throws IOException {
      super(stream, document);
    }

    @Override
    protected COSBase parseDirObject() throws IOException {
      countValue();
      return super.parseDirObject();
    }

    @Override
    protected COSName parseCOSName() throws IOException {
      countValue();
      long start = source.getPosition();
      COSName name = super.parseCOSName();
      ParsedNames.SHARED.read(1, source.getPosition() - start);
      return name;
    }

    @Override
    protected COSArray parseCOSArray() throws IOException {
      enter();
      try {
        return super.parseCOSArray();
      } finally {
        nesting--;
      }
    }

    @Override
    protected COSDictionary parseCOSDictionary(boolean isDirect) throws IOException {
      enter();
      try {
        return super.parseCOSDictionary(isDirect);
      } finally {
        nesting--;
      }
    }
  }

  /** Recusa qualquer {@code /Encrypt}, sem tentar senha, nem a vazia. */
  @Override
  protected void prepareDecryption() {
    if (document.getTrailer().containsKey(COSName.ENCRYPT)) {
      throw new PdfRefusedException(PdfRefusal.ENCRYPTED);
    }
  }

  // Fluxos

  /**
   * Mede o fluxo antes de entregá-lo. Todo fluxo do arquivo nasce aqui, inclusive o da tabela de
   * referências, o único lido fora de um objeto.
   */
  @Override
  protected COSStream parseCOSStream(COSDictionary dictionary) throws IOException {
    COSStream stream = super.parseCOSStream(dictionary);
    long position = source.getPosition();
    List<COSName> filters = filtersOf(stream);
    if (resolving == 0) {
      requireReferenceStream(stream, filters);
    }
    measure(stream, filters);
    source.seek(position);
    return stream;
  }

  /** Entrada de largura zero não consome byte, e a quantidade viria só do número no arquivo. */
  private static void requireReferenceStream(COSStream stream, List<COSName> filters) {
    COSArray widths = stream.getCOSArray(COSName.W);
    if (!GENERAL_FILTERS.containsAll(filters)
        || widths == null
        || widths.toCOSNumberIntegerList().stream()
            .allMatch(width -> width == null || width <= 0)) {
      throw malformed();
    }
  }

  /**
   * Nomes dos filtros. O PDFBox descarta o filtro repetido e decodificaria o fluxo de outro jeito
   * que o leitor do signatário; o arquivo com filtro repetido é recusado.
   */
  private List<COSName> filtersOf(COSStream stream) {
    COSBase value = stream.getFilters();
    List<COSName> filters = new ArrayList<>();
    if (value instanceof COSArray array) {
      if (array.size() > limits.filters()) {
        throw exceeded();
      }
      for (int i = 0; i < array.size(); i++) {
        if (!(array.getObject(i) instanceof COSName name)) {
          throw malformed();
        }
        filters.add(name);
      }
    } else if (value instanceof COSName name) {
      filters.add(name);
    } else if (value != null) {
      throw malformed();
    }
    if (new HashSet<>(filters).size() != filters.size()) {
      throw malformed();
    }
    return filters;
  }

  private void measure(COSStream stream, List<COSName> filters) throws IOException {
    requirePredictorRowWithinLimit(stream);
    @Nullable RandomAccessRead previous = null;
    for (int i = 0; i < filters.size(); i++) {
      COSName filter = filters.get(i);
      if (IMAGE_FILTERS.contains(filter)) {
        if (i != filters.size() - 1) {
          throw malformed();
        }
        return;
      }
      if (!GENERAL_FILTERS.contains(filter)) {
        throw malformed();
      }
      boolean last = i == filters.size() - 1;
      RandomAccessReadWriteBuffer kept = last ? null : new RandomAccessReadWriteBuffer();
      try (InputStream input =
              previous == null
                  ? stream.createRawInputStream()
                  : new RandomAccessInputStream(previous);
          OutputStream output = new CountingOutput(kept)) {
        FilterFactory.INSTANCE.getFilter(filter).decode(input, output, stream, i);
      }
      if (kept != null) {
        kept.seek(0);
      }
      previous = kept;
    }
  }

  /** O preditor reserva duas linhas do tamanho escrito no arquivo antes de ler o primeiro byte. */
  private void requirePredictorRowWithinLimit(COSStream stream) {
    COSBase parameters = stream.getDictionaryObject(COSName.DP, COSName.DECODE_PARMS);
    if (parameters instanceof COSArray array) {
      for (int i = 0; i < array.size(); i++) {
        requireRowWithinLimit(array.getObject(i));
      }
    } else {
      requireRowWithinLimit(parameters);
    }
  }

  private void requireRowWithinLimit(@Nullable COSBase parameters) {
    if (!(parameters instanceof COSDictionary dictionary)
        || dictionary.getInt(COSName.PREDICTOR) <= 1) {
      return;
    }
    long colors = Math.min(dictionary.getInt(COSName.COLORS, 1), 32);
    long bits = dictionary.getInt(COSName.BITS_PER_COMPONENT, 8);
    long columns = dictionary.getInt(COSName.COLUMNS, 1);
    if (colors < 1 || bits < 1 || bits > 32 || columns < 1) {
      throw malformed();
    }
    long rowBits = colors * bits * columns;
    if (rowBits > Integer.MAX_VALUE - 7 || rowBits / 8 > limits.streamBytes()) {
      throw exceeded();
    }
  }

  /** Conta os bytes decodificados e os descarta, ou os guarda para o filtro seguinte. */
  private final class CountingOutput extends OutputStream {

    private final @Nullable OutputStream next;
    private long written;

    CountingOutput(@Nullable RandomAccessReadWriteBuffer kept) {
      this.next = kept == null ? null : new RandomAccessOutputStream(kept);
    }

    @Override
    public void write(int value) throws IOException {
      count(1);
      if (next != null) {
        next.write(value);
      }
    }

    @Override
    public void write(byte[] buffer, int offset, int length) throws IOException {
      count(length);
      if (next != null) {
        next.write(buffer, offset, length);
      }
    }

    private void count(int length) {
      written += length;
      decoded += length;
      if (written > limits.streamBytes() || decoded > limits.totalBytes()) {
        throw exceeded();
      }
      requireNotInterrupted();
    }
  }
}
