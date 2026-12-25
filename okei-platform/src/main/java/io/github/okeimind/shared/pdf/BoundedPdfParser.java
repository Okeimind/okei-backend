package io.github.okeimind.shared.pdf;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSDocument;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNull;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSObject;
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
import org.apache.pdfbox.util.StringUtil;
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

  private static final Set<COSName> FLATE =
      Set.of(COSName.FLATE_DECODE, COSName.FLATE_DECODE_ABBREVIATION);

  /** Filtros de imagem: não são decodificados aqui e só podem ser o último do fluxo. */
  private static final Set<COSName> IMAGE_FILTERS =
      Set.of(
          COSName.DCT_DECODE,
          COSName.DCT_DECODE_ABBREVIATION,
          COSName.CCITTFAX_DECODE,
          COSName.CCITTFAX_DECODE_ABBREVIATION,
          COSName.JPX_DECODE,
          COSName.JBIG2_DECODE);

  private static final char[] OBJECT = {'o', 'b', 'j'};

  /** Quanto do fim do arquivo o PDFBox lê para achar o último {@code startxref}. */
  private static final int TAIL = 2048;

  /** Bytes de uma entrada da tabela em fluxo, o mesmo teto do PDFBox. */
  private static final int WIDEST_ROW = 20;

  /** O que pode haver do último {@code startxref} em diante. */
  private static final Pattern END_OF_FILE =
      Pattern.compile(
          "startxref[\\x00\\t\\n\\f\\r ]+\\d+[\\x00\\t\\n\\f\\r ]+%%EOF[\\x00\\t\\n\\f\\r ]*");

  private final PdfLimits limits;
  private final long length;

  /** Cada objeto da tabela e a seção mais nova que o define; a seção 0 é a última do arquivo. */
  private final Map<COSObjectKey, Integer> objects = new HashMap<>();

  /** Os fluxos de objetos que cada seção da tabela aponta. */
  private final List<Set<Long>> containers = new ArrayList<>();

  private final Set<Long> sectionOffsets = new HashSet<>();
  private @Nullable Map<Long, COSObjectKey> objectOffsets;
  private long entries;

  /** Números que a tabela em leitura já listou. Um arquivo híbrido tem duas tabelas por seção. */
  private final Set<Long> tableNumbers = new HashSet<>();

  private final Map<Long, Integer> generations = new HashMap<>();

  private final Map<Long, Map<COSObjectKey, @Nullable COSBase>> objectStreams = new HashMap<>();
  private final Map<Long, Set<Long>> compressedNumbers = new HashMap<>();

  /** Bytes que cada possível fluxo de objetos ocupa descomprimido, com o que os filtros guardam. */
  private final Map<Long, Long> expanded = new HashMap<>();

  /** Possíveis fluxos de objetos que não descomprimem até o fim. */
  private final Set<Long> damagedStreams = new HashSet<>();

  private final FreeEntries free;
  private final Set<COSObjectKey> freed = new HashSet<>();
  private final Map<COSObjectKey, @Nullable COSBase> freedValues = new HashMap<>();
  private boolean inTable;
  private long nextRow;
  private long rowsLeft;

  /** Número da linha da tabela em leitura, até o PDFBox a guardar; o que ele não guarda é livre. */
  private long unusedRow = -1;

  private final ValueBudget budget;
  private long decoded;
  private long buffered;
  private boolean damaged;
  private int nesting;
  private int resolving;

  BoundedPdfParser(RandomAccessRead content, PdfLimits limits, StreamCacheCreateFunction cache)
      throws IOException {
    super(content, "", null, null, cache);
    this.limits = limits;
    this.length = content.length();
    this.budget =
        new ValueBudget(
            limits,
            (number, generation) -> Integer.valueOf(generation).equals(generations.get(number)));
    this.free = new FreeEntries(budget);
    this.xrefTrailerResolver = new CountingResolver();
  }

  // Quantidade de objetos e de valores

  /** Conta as entradas antes de guardá-las. Cobre a tabela em texto e a em fluxo. */
  private final class CountingResolver extends XrefTrailerResolver {

    @Override
    public void nextXrefObj(long startBytePos, XRefType type) {
      budget.section();
      free.section(type == XRefType.STREAM);
      containers.add(new HashSet<>());
      sectionOffsets.add(startBytePos);
      super.nextXrefObj(startBytePos, type);
    }

    @Override
    public void setXRef(COSObjectKey key, long offset) {
      budget.entry();
      entries++;
      if (entries > length) {
        throw ValueBudget.exceeded();
      }
      unusedRow = -1;
      if (objects.putIfAbsent(key, containers.size() - 1) == null) {
        if (objects.size() > limits.objects()) {
          throw ValueBudget.exceeded();
        }
        if (free.freedLater(key.getNumber())) {
          budget.freed();
          freed.add(key);
        }
      }
      requireOneEntry(key);
      if (offset < 0) {
        containers.getLast().add(-offset);
      }
      super.setXRef(key, offset);
    }
  }

  /**
   * Recusa o número que a mesma tabela lista duas vezes e o que tem gerações diferentes no arquivo:
   * cada leitor escolhe um dos objetos.
   */
  private void requireOneEntry(COSObjectKey key) {
    Integer generation = generations.putIfAbsent(key.getNumber(), key.getGeneration());
    if (!tableNumbers.add(key.getNumber())
        || (generation != null && generation != key.getGeneration())) {
      throw malformed();
    }
  }

  @Override
  protected boolean parseXrefTable(long startByteOffset) throws IOException {
    tableNumbers.clear();
    inTable = true;
    rowsLeft = 0;
    try {
      return super.parseXrefTable(startByteOffset);
    } finally {
      closeRow();
      inTable = false;
    }
  }

  /** Segue a leitura do PDFBox: a linha que não é entrada diz o primeiro número e quantos são. */
  private void tableLine(String line) {
    closeRow();
    String[] parts = StringUtil.splitOnSpace(line);
    if (rowsLeft > 0) {
      rowsLeft = parts.length < 3 ? 0 : rowsLeft - 1;
      if (parts.length >= 3) {
        unusedRow = nextRow++;
      }
    } else if (parts.length == 2) {
      try {
        nextRow = Long.parseLong(parts[0]);
        rowsLeft = Integer.parseInt(parts[1]);
      } catch (NumberFormatException e) {
        throw malformed();
      }
    }
  }

  private void closeRow() {
    if (unusedRow >= 0) {
      free.inTable(unusedRow);
      unusedRow = -1;
    }
  }

  private static PdfRefusedException malformed() {
    return new PdfRefusedException(PdfRefusal.MALFORMED);
  }

  private void enter() {
    nesting++;
    if (nesting > limits.depth()) {
      throw ValueBudget.exceeded();
    }
  }

  @Override
  protected COSBase parseDirObject() throws IOException {
    skipSpaces();
    budget.value(source);
    if (source.peek() == 'R') {
      budget.reference();
    }
    COSBase value = super.parseDirObject();
    budget.read(value);
    return value;
  }

  /** No dicionário, o PDFBox lê a letra da referência por aqui. */
  @Override
  protected void readExpectedChar(char expected) throws IOException {
    if (expected == 'R') {
      budget.reference();
    }
    super.readExpectedChar(expected);
  }

  @Override
  protected String readString() throws IOException {
    skipSpaces();
    budget.word(source, this::isEndOfName);
    return super.readString();
  }

  @Override
  protected COSName parseCOSName() throws IOException {
    budget.nameAhead(source, this::isEndOfName);
    long start = source.getPosition();
    COSName name = super.parseCOSName();
    budget.name(name, source.getPosition() - start);
    return name;
  }

  @Override
  protected COSArray parseCOSArray() throws IOException {
    enter();
    budget.array();
    try {
      return super.parseCOSArray();
    } finally {
      nesting--;
    }
  }

  @Override
  protected COSDictionary parseCOSDictionary(boolean isDirect) throws IOException {
    enter();
    budget.dictionary();
    try {
      return super.parseCOSDictionary(isDirect);
    } finally {
      nesting--;
    }
  }

  @Override
  protected String readLine() throws IOException {
    budget.word(source, this::isEOL);
    String line = super.readLine();
    if (inTable) {
      tableLine(line);
    }
    return line;
  }

  // Leitura de objeto

  /**
   * Toda leitura de objeto indireto passa por aqui, na abertura ou depois dela. O erro sai como
   * recusa: o PDFBox trocaria a {@link IOException} por um objeto nulo, e o objeto quebrado
   * passaria despercebido.
   *
   * <p>O objeto fora de fluxo é lido aqui, e não pela biblioteca, por causa do fim dele ({@link
   * #requireEndOfObject}).
   */
  @Override
  protected synchronized COSBase parseObjectDynamically(
      COSObjectKey key, boolean requireExistingNotCompressedObj) throws IOException {
    return isFreed(key) ? null : read(key, () -> parse(key, requireExistingNotCompressedObj));
  }

  /**
   * Se a revisão mais nova que fala do número o marcou como livre, ou se liberou o fluxo de objetos
   * em que ele está. A referência a ele vale nulo, como manda o formato.
   */
  boolean isFreed(COSObjectKey key) {
    if (freed.isEmpty()) {
      return false;
    }
    if (freed.contains(key)) {
      return true;
    }
    Long offset = document.getXrefTable().get(key);
    return offset != null && offset < 0 && freed.contains(getObjectKey(-offset, 0));
  }

  /** O valor que o objeto liberado tinha. */
  synchronized @Nullable COSBase freedValue(COSObjectKey key) {
    if (!freedValues.containsKey(key)) {
      Long offset = document.getXrefTable().get(key);
      freedValues.put(
          key,
          offset == null || offset == 0
              ? null
              : read(
                  key,
                  () ->
                      offset > 0
                          ? parseObjectAt(offset, key)
                          : parseObjectStreamObject(-offset, key)));
    }
    return freedValues.get(key);
  }

  private interface Reading {
    @Nullable COSBase run() throws IOException;
  }

  private @Nullable COSBase read(COSObjectKey key, Reading reading) {
    resolving++;
    int outerNesting = nesting;
    nesting = 0;
    try {
      if (resolving > limits.depth()) {
        throw ValueBudget.exceeded();
      }
      return reading.run();
    } catch (PdfRefusedException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw malformed();
    } finally {
      nesting = outerNesting;
      resolving--;
    }
  }

  private @Nullable COSBase parse(COSObjectKey key, boolean requireExistingNotCompressedObj)
      throws IOException {
    Long offset = document.getXrefTable().get(key);
    COSObject reference = document.getObjectFromPool(key);
    if (offset == null || offset <= 0 || !reference.isObjectNull()) {
      return super.parseObjectDynamically(key, requireExistingNotCompressedObj);
    }
    COSBase value = parseObjectAt(offset, key);
    if (value instanceof COSNull) {
      reference.setToNull();
    }
    return value;
  }

  private COSBase parseObjectAt(long offset, COSObjectKey key) throws IOException {
    source.seek(offset);
    requireObjectHeader(key);
    COSBase value = parseDirObject();
    if (value == null) {
      throw malformed();
    }
    value.setDirect(false);
    value.setKey(key);
    long end = source.getPosition();
    if (readString().equals("stream")) {
      if (!(value instanceof COSDictionary dictionary)) {
        throw malformed();
      }
      source.seek(end);
      value = parseCOSStream(dictionary);
      if (dictionary.containsKey(COSName.N)) {
        expanded.put(key.getNumber(), buffered);
        if (damaged) {
          damagedStreams.add(key.getNumber());
        }
      }
    } else {
      source.seek(end);
    }
    requireEndOfObject();
    return value;
  }

  private void requireObjectHeader(COSObjectKey key) throws IOException {
    if (readObjectNumber() != key.getNumber() || readGenerationNumber() != key.getGeneration()) {
      throw malformed();
    }
    readExpectedString(OBJECT, true);
  }

  /**
   * O objeto termina em {@code endobj}. Sem ele, só é aceito se depois do valor houver apenas
   * espaço ou comentário até um marco que está exatamente onde a tabela diz: o cabeçalho de outro
   * objeto ou uma seção da tabela. Assim não sobra byte que outro leitor pudesse ler como conteúdo.
   */
  private void requireEndOfObject() throws IOException {
    skipSpaces();
    long end = source.getPosition();
    if (readString().startsWith("endobj")) {
      return;
    }
    source.seek(end);
    COSObjectKey next = objectAt(end);
    if (next != null) {
      requireObjectHeader(next);
    } else if (!sectionOffsets.contains(end) || !readString().equals("xref")) {
      throw malformed();
    }
  }

  private @Nullable COSObjectKey objectAt(long position) {
    if (objectOffsets == null) {
      budget.offsets(document.getXrefTable().size());
      Map<Long, COSObjectKey> offsets = new HashMap<>();
      document
          .getXrefTable()
          .forEach((key, offset) -> {
            if (offset > 0) {
              offsets.put(offset, key);
            }
          });
      objectOffsets = offsets;
    }
    return objectOffsets.get(position);
  }

  /**
   * Lê o fluxo de objetos inteiro com o mesmo contador. O parser que a biblioteca usaria aqui é de
   * outra classe e não passaria pelos métodos acima.
   */
  @Override
  protected @Nullable COSBase parseObjectStreamObject(long number, COSObjectKey key)
      throws IOException {
    return objectStream(number).remove(key);
  }

  private Map<COSObjectKey, @Nullable COSBase> objectStream(long number) throws IOException {
    Map<COSObjectKey, @Nullable COSBase> content = objectStreams.get(number);
    if (content == null) {
      COSObjectKey containerKey = getObjectKey(number, 0);
      COSBase container =
          isFreed(containerKey)
              ? freedValue(containerKey)
              : document.getObjectFromPool(containerKey).getObject();
      if (!(container instanceof COSStream stream)
          || !GENERAL_FILTERS.containsAll(filtersOf(stream))
          || stream.getInt(COSName.N) > length
          || damagedStreams.contains(number)) {
        throw malformed();
      }
      budget.objectStream(expanded.getOrDefault(number, 0L));
      ObjectStreamParser parser = new ObjectStreamParser(stream, document);
      content = parser.parseAllObjects();
      objectStreams.put(number, content);
      compressedNumbers.put(number, parser.numbers);
    }
    return content;
  }

  /**
   * Recusa o número de objeto que está em dois fluxos de objetos da mesma revisão: cada leitor
   * escolhe um. O fluxo que uma revisão mais nova substituiu fica fora, porque o conteúdo de antes
   * não está mais ao alcance desta leitura.
   */
  synchronized void requireEachCompressedNumberOnce() throws IOException {
    for (int section = 0; section < containers.size(); section++) {
      Set<Long> seen = new HashSet<>();
      for (long container : containers.get(section)) {
        Integer definedIn = objects.get(getObjectKey(container, 0));
        if (definedIn == null || definedIn < section) {
          continue;
        }
        objectStream(container);
        for (long number : compressedNumbers.get(container)) {
          budget.count();
          if (!seen.add(number)) {
            throw malformed();
          }
        }
      }
    }
  }

  private final class ObjectStreamParser extends PDFObjectStreamParser {

    private final Set<Long> numbers = new HashSet<>();

    ObjectStreamParser(COSStream stream, COSDocument document) throws IOException {
      super(stream, document);
    }

    /** O PDFBox só chama este método aqui para o cabeçalho do fluxo. */
    @Override
    protected long readObjectNumber() throws IOException {
      budget.compressedNumber();
      long number = super.readObjectNumber();
      if (!numbers.add(number)) {
        throw malformed();
      }
      return number;
    }

    /** O mapa de chaves da tabela é o mesmo para todos os fluxos, em vez de um para cada. */
    @Override
    protected COSObjectKey getObjectKey(long number, int generation) {
      return BoundedPdfParser.this.getObjectKey(number, generation);
    }

    @Override
    protected COSBase parseDirObject() throws IOException {
      skipSpaces();
      budget.value(source);
      if (source.peek() == 'R') {
        budget.reference();
      }
      COSBase value = super.parseDirObject();
      budget.read(value);
      return value;
    }

    /** No dicionário, o PDFBox lê a letra da referência por aqui. */
    @Override
    protected void readExpectedChar(char expected) throws IOException {
      if (expected == 'R') {
        budget.reference();
      }
      super.readExpectedChar(expected);
    }

    @Override
    protected String readString() throws IOException {
      skipSpaces();
      budget.word(source, this::isEndOfName);
      return super.readString();
    }

    @Override
    protected COSName parseCOSName() throws IOException {
      budget.nameAhead(source, this::isEndOfName);
      long start = source.getPosition();
      COSName name = super.parseCOSName();
      budget.name(name, source.getPosition() - start);
      return name;
    }

    @Override
    protected COSArray parseCOSArray() throws IOException {
      enter();
      budget.array();
      try {
        return super.parseCOSArray();
      } finally {
        nesting--;
      }
    }

    @Override
    protected COSDictionary parseCOSDictionary(boolean isDirect) throws IOException {
      enter();
      budget.dictionary();
      try {
        return super.parseCOSDictionary(isDirect);
      } finally {
        nesting--;
      }
    }
  }

  /**
   * Do último {@code startxref} em diante só há o número, {@code %%EOF} e espaço. Com outra coisa
   * ali, alguns leitores partem de outra revisão do arquivo.
   */
  @Override
  protected COSDictionary retrieveTrailer() throws IOException {
    byte[] tail = new byte[(int) Math.min(length, TAIL)];
    source.seek(length - tail.length);
    source.readFully(tail);
    source.seek(0);
    String end = new String(tail, StandardCharsets.ISO_8859_1);
    int start = end.lastIndexOf("startxref");
    if (start < 0 || !END_OF_FILE.matcher(end.substring(start)).matches()) {
      throw malformed();
    }
    return super.retrieveTrailer();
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
   * referências, o único lido fora de um objeto. Com o {@code /Length} errado, o PDFBox procura o
   * fim do fluxo no conteúdo e troca o valor, mesmo no modo estrito; aqui o arquivo é recusado.
   */
  @Override
  protected COSStream parseCOSStream(COSDictionary dictionary) throws IOException {
    budget.stream();
    long start = source.getPosition();
    long declared =
        dictionary.getDictionaryObject(COSName.LENGTH) instanceof COSNumber number
            ? number.longValue()
            : -1;
    source.seek(start);
    COSStream stream = super.parseCOSStream(dictionary);
    if (stream.getLong(COSName.LENGTH) != declared) {
      throw malformed();
    }
    long position = source.getPosition();
    List<COSName> filters = filtersOf(stream);
    if (resolving == 0) {
      requireReferenceStream(stream, filters);
      tableNumbers.clear();
    }
    measure(stream, filters);
    if (resolving == 0) {
      if (damaged) {
        throw malformed();
      }
      budget.referenceStream(buffered);
      readFreeEntries(stream);
    }
    source.seek(position);
    return stream;
  }

  /**
   * Os números da tabela em fluxo cabem entre si e no arquivo. A largura do segundo campo, que diz
   * onde está o objeto, é obrigatória: sem byte por entrada, a quantidade viria só do {@code
   * /Index}. A soma das larguras acima de 20 o PDFBox também recusa, mas só depois que a linha já
   * foi reservada em {@link #readFreeEntries}.
   */
  private void requireReferenceStream(COSStream stream, List<COSName> filters) {
    COSArray widths = stream.getCOSArray(COSName.W);
    if (!GENERAL_FILTERS.containsAll(filters)
        || widths == null
        || widths.size() != 3
        || widths.getInt(1) < 1
        || rowOf(widths) > WIDEST_ROW) {
      throw malformed();
    }
    long size = wholeNumber(stream.getDictionaryObject(COSName.SIZE));
    COSArray index = stream.getCOSArray(COSName.INDEX);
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
      if (counted > length) {
        throw ValueBudget.exceeded();
      }
    }
  }

  private static long rowOf(COSArray widths) {
    long row = 0;
    for (int i = 0; i < widths.size(); i++) {
      row += wholeNumber(widths.get(i));
    }
    return row;
  }

  /**
   * Um inteiro que cabe em 31 bits. O PDFBox corta alguns números maiores e outros não, e a mesma
   * tabela teria uma quantidade de entradas para ele e outra para esta leitura.
   */
  private static int wholeNumber(@Nullable COSBase value) {
    if (value instanceof COSInteger number
        && number.longValue() >= 0
        && number.longValue() <= Integer.MAX_VALUE) {
      return number.intValue();
    }
    throw malformed();
  }

  /**
   * O primeiro campo da entrada diz o tipo: zero é livre. Sem ele, toda entrada está em uso. Se
   * falta alguma das entradas que a tabela declara, ou se o tipo não é 0, 1 nem 2, o arquivo é
   * recusado: o PDFBox corta o tipo em 32 bits e lê os desconhecidos como objeto em fluxo.
   */
  private void readFreeEntries(COSStream stream) throws IOException {
    free.beforeStream();
    COSArray widths = Objects.requireNonNull(stream.getCOSArray(COSName.W));
    int type = widths.getInt(0);
    byte[] row = new byte[(int) rowOf(widths)];
    COSArray index = stream.getCOSArray(COSName.INDEX);
    int ranges = index == null ? 1 : index.size() / 2;
    try (InputStream rows = new BufferedInputStream(stream.createInputStream())) {
      for (int i = 0; i < ranges; i++) {
        long first = index == null ? 0 : index.getInt(2 * i);
        long end = index == null ? stream.getInt(COSName.SIZE) : first + index.getInt(2 * i + 1);
        for (long number = first; number < end; number++) {
          if (rows.readNBytes(row, 0, row.length) < row.length) {
            throw malformed();
          }
          if (type > 0 && typeOf(row, type) == 0) {
            free.inStream(number);
          }
        }
      }
    }
  }

  private static int typeOf(byte[] row, int width) {
    for (int i = 0; i < width - 1; i++) {
      if (row[i] != 0) {
        throw malformed();
      }
    }
    int type = row[width - 1];
    if (type < 0 || type > 2) {
      throw malformed();
    }
    return type;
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
        throw ValueBudget.exceeded();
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

  /**
   * Decodifica o fluxo contando a saída. O PDFBox aceita pela metade o Flate danificado; num fluxo
   * de que depende o que cada objeto é, isso fica em {@link #damaged}, e quem o usa recusa.
   */
  private void measure(COSStream stream, List<COSName> filters) throws IOException {
    requirePredictorRowWithinLimit(stream);
    boolean needed = resolving == 0 || stream.containsKey(COSName.N);
    damaged = false;
    buffered = filters.isEmpty() ? stream.getLong(COSName.LENGTH) : 0;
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
      if (needed && FLATE.contains(filter)) {
        try (InputStream input =
            previous == null
                ? stream.createRawInputStream()
                : new RandomAccessInputStream(previous)) {
          damaged |= !FlateData.isWhole(input);
        }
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
      throw ValueBudget.exceeded();
    }
    budget.require(rowBits / 4);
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
      buffered += length;
      decoded += length;
      if (written > limits.streamBytes() || decoded > limits.totalBytes()) {
        throw ValueBudget.exceeded();
      }
      if (next != null) {
        budget.require(buffered);
      }
      ValueBudget.requireNotInterrupted();
    }
  }
}
