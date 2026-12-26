package io.github.okeimind.shared.pdf;

import io.github.okeimind.shared.pdf.ReferenceRows.Row;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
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

  private final PdfLimits limits;
  private final long length;

  /** Cada número da tabela, como a seção mais nova que o define o declara. */
  private final Map<Long, Listed> listed = new HashMap<>();

  /** Os fluxos de objetos que cada seção da tabela aponta. */
  private final List<Set<Long>> containers = new ArrayList<>();

  private final Set<Long> sectionOffsets = new HashSet<>();
  private final ObjectSyntax syntax;
  private final TableSyntax tableSyntax;

  /** Onde está o {@code startxref} no fim de cada seção lida. */
  private final Set<Long> sectionEnds = new HashSet<>();

  /** O {@code /Length} da última tabela em fluxo lida. */
  private long tableLength;

  private @Nullable Map<Long, COSObjectKey> objectOffsets;
  private long entries;

  /** Números que a seção em leitura já listou em uso, na tabela em texto ou na em fluxo. */
  private final Set<Long> tableNumbers = new HashSet<>();

  private final Map<Long, Map<COSObjectKey, COSBase>> objectStreams = new HashMap<>();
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

  /** Linha da tabela em texto que o PDFBox ainda não entregou. */
  private @Nullable Row textRow;

  /** Entradas da tabela em fluxo que o PDFBox está entregando, e quantas em uso faltam. */
  private @Nullable ReferenceRows streamRows;

  private long undelivered;
  private XrefTrailerResolver.@Nullable XRefType newerSection;
  private boolean rootInTheLastTrailer;

  /** Alguma seção já lida tem {@code /XRefStm}: a tabela em texto dela e outra em fluxo. */
  private boolean hybrid;

  private boolean hybridStreamNext;
  private long hybridStream;
  private boolean inHybridStream;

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
    this.budget = new ValueBudget(limits, this::isListed);
    this.free = new FreeEntries(budget);
    this.syntax = new ObjectSyntax(source, limits.depth());
    this.tableSyntax = new TableSyntax(source, limits.depth());
    this.xrefTrailerResolver = new CountingResolver();
  }

  // Quantidade de objetos e de valores

  /** O que a tabela diz de um número. A seção 0 é a última do arquivo. */
  private record Listed(int generation, long place, int index, int section) {}

  private boolean isListed(long number, int generation) {
    Listed entry = listed.get(number);
    return entry != null && entry.generation() == generation;
  }

  /**
   * Conta as entradas antes de guardá-las e confere cada uma com o que o arquivo declara. Cobre a
   * tabela em texto e a em fluxo.
   */
  private final class CountingResolver extends XrefTrailerResolver {

    /**
     * O {@code /Prev} de uma tabela em fluxo só leva a outra em fluxo, e o de um arquivo híbrido
     * nunca chega a uma. Fora disso, há leitor que abandona a tabela nova e mostra a revisão
     * antiga.
     */
    @Override
    public void nextXrefObj(long startBytePos, XRefType type) {
      if (type == XRefType.TABLE ? newerSection == XRefType.STREAM : hybrid) {
        throw malformed();
      }
      if (type == XRefType.STREAM) {
        requireStreamSection(startBytePos);
      }
      newerSection = type;
      inHybridStream = false;
      budget.section();
      free.section(type == XRefType.STREAM);
      containers.add(new HashSet<>());
      sectionOffsets.add(startBytePos);
      super.nextXrefObj(startBytePos, type);
    }

    /** O PDFBox junta os dicionários das seções e usaria a raiz de uma revisão antiga. */
    @Override
    public void setTrailer(COSDictionary trailer) {
      if (containers.size() == 1) {
        rootInTheLastTrailer = trailer.containsKey(COSName.ROOT);
      }
      requireTrailerKeys(trailer);
      if (trailer.containsKey(COSName.XREF_STM)) {
        hybridStream = ReferenceRows.wholeNumber(trailer.getItem(COSName.XREF_STM));
        if (newerSection == XRefType.TABLE) {
          hybrid = true;
          hybridStreamNext = true;
          free.beforeHybridStream();
        }
      }
      super.setTrailer(trailer);
    }

    @Override
    public void setXRef(COSObjectKey key, long offset) {
      budget.entry();
      entries++;
      if (entries > length) {
        throw ValueBudget.exceeded();
      }
      Row row = declared();
      if (row.number() != key.getNumber()
          || row.generation() != key.getGeneration()
          || row.place() != offset
          || row.index() != key.getStreamIndex()) {
        throw malformed();
      }
      Listed entry =
          new Listed(key.getGeneration(), offset, key.getStreamIndex(), containers.size() - 1);
      Listed newer = listed.putIfAbsent(row.number(), entry);
      if (!tableNumbers.add(row.number())
          || (inHybridStream && free.freedInText(row.number()))
          || (newer != null && newer.generation() != entry.generation())) {
        throw malformed();
      }
      if (newer == null) {
        if (listed.size() > limits.objects()) {
          throw ValueBudget.exceeded();
        }
        if (free.freedLater(row.number())) {
          budget.freed();
          freed.add(key);
        }
      }
      if (offset < 0) {
        containers.getLast().add(-offset);
      }
      super.setXRef(key, offset);
    }
  }

  /**
   * As chaves que levam à página, escritas no próprio dicionário. Com o {@code /Size} ausente ou o
   * {@code /Prev} zerado, há leitor que refaz a tabela pelo corpo do arquivo.
   */
  private static void requireTrailerKeys(COSDictionary trailer) {
    ReferenceRows.wholeNumber(trailer.getItem(COSName.SIZE));
    if (trailer.containsKey(COSName.PREV)
        && ReferenceRows.wholeNumber(trailer.getItem(COSName.PREV)) == 0) {
      throw malformed();
    }
    if (trailer.containsKey(COSName.ROOT)
        && !(trailer.getItem(COSName.ROOT) instanceof COSObject)) {
      throw malformed();
    }
  }

  private void requireStreamSection(long start) {
    try {
      long position = source.getPosition();
      sectionEnds.add(tableSyntax.requireStreamSection(start, tableLength));
      source.seek(position);
    } catch (IOException e) {
      throw malformed();
    }
  }

  /** A próxima entrada em uso que o arquivo declara. */
  private Row declared() {
    Row row = textRow;
    if (inTable) {
      textRow = null;
    } else {
      row = nextStreamRow();
      undelivered--;
    }
    if (row == null || row.isFree()) {
      throw malformed();
    }
    return row;
  }

  private @Nullable Row nextStreamRow() {
    if (streamRows == null) {
      return null;
    }
    try {
      Row row = streamRows.next();
      while (row != null && row.isFree()) {
        row = streamRows.next();
      }
      return row;
    } catch (IOException e) {
      throw malformed();
    }
  }

  private void requireStreamDelivered() throws IOException {
    if (undelivered != 0) {
      throw malformed();
    }
    if (streamRows != null) {
      streamRows.close();
      streamRows = null;
    }
  }

  /**
   * O PDFBox entregou exatamente o que as tabelas declaram, e a raiz é a da última revisão. Assim,
   * um número que ele leia de outro jeito recusa o arquivo, sem depender de qual foi.
   */
  private void requireDeclaredTable() throws IOException {
    requireStreamDelivered();
    Map<COSObjectKey, Long> table = document.getXrefTable();
    if (!rootInTheLastTrailer || table.size() != listed.size()) {
      throw malformed();
    }
    table.forEach((key, place) -> {
      Listed entry = listed.get(key.getNumber());
      if (entry == null
          || entry.generation() != key.getGeneration()
          || entry.place() != place.longValue()) {
        throw malformed();
      }
    });
  }

  @Override
  protected boolean parseXrefTable(long startByteOffset) throws IOException {
    requireStreamDelivered();
    tableNumbers.clear();
    sectionEnds.add(tableSyntax.requireTextSection(startByteOffset));
    source.seek(startByteOffset);
    inTable = true;
    rowsLeft = 0;
    try {
      boolean parsed = super.parseXrefTable(startByteOffset);
      // Fora do finally: a linha pendente trocaria o motivo de uma recusa no meio da tabela.
      closeRow();
      return parsed;
    } finally {
      inTable = false;
    }
  }

  /** Uma linha da tabela em texto, já conferida pela {@link TableSyntax}. */
  private void tableLine(String line) {
    closeRow();
    if (rowsLeft > 0) {
      rowsLeft--;
      textRow = row(nextRow++, line);
    } else {
      int space = line.indexOf(' ');
      nextRow = Long.parseLong(line, 0, space, 10);
      rowsLeft = Long.parseLong(line.substring(space + 1).trim());
    }
  }

  /** A posição zero, que alguns geradores dão ao número sem uso, o PDFBox também não guarda. */
  private static Row row(long number, String line) {
    long position = Long.parseLong(line, 0, 10, 10);
    return line.charAt(17) == 'f' || position == 0
        ? new Row(number, 0, 0, -1)
        : new Row(number, Long.parseLong(line, 11, 16, 10), position, -1);
  }

  private void closeRow() {
    if (textRow != null) {
      if (!textRow.isFree()) {
        throw malformed();
      }
      free.inTable(textRow.number());
      textRow = null;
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
    syntax.requireObjectHeader(offset);
    source.seek(offset);
    requireObjectHeader(key);
    long start = source.getPosition();
    COSBase value = parseDirObject();
    if (value == null) {
      throw malformed();
    }
    long end = source.getPosition();
    requireSyntax(syntax, start, end);
    source.seek(end);
    value.setDirect(false);
    value.setKey(key);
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

  /** O PDFBox leu o valor inteiro, e só ele. */
  private static void requireSyntax(ObjectSyntax syntax, long start, long end) throws IOException {
    if (syntax.endOfValue(start) != syntax.endOfSpaces(end)) {
      throw malformed();
    }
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
    COSBase value = objectStream(number).remove(key);
    if (value == null) {
      throw malformed();
    }
    return value;
  }

  private Map<COSObjectKey, COSBase> objectStream(long number) throws IOException {
    Map<COSObjectKey, COSBase> content = objectStreams.get(number);
    if (content == null) {
      COSObjectKey containerKey = getObjectKey(number, 0);
      COSBase container =
          isFreed(containerKey)
              ? freedValue(containerKey)
              : document.getObjectFromPool(containerKey).getObject();
      if (!(container instanceof COSStream stream)
          || !GENERAL_FILTERS.containsAll(filtersOf(stream))
          || ReferenceRows.wholeNumber(stream.getDictionaryObject(COSName.N)) > length
          || damagedStreams.contains(number)) {
        throw malformed();
      }
      budget.objectStream(expanded.getOrDefault(number, 0L));
      ObjectStreamParser parser = new ObjectStreamParser(stream, document);
      content =
          parser.contents(
              number,
              stream.getInt(COSName.N),
              ReferenceRows.wholeNumber(stream.getDictionaryObject(COSName.FIRST)));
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
        Listed entry = listed.get(container);
        if (entry == null || entry.generation() != 0 || entry.section() < section) {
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

  private record Compressed(long number, long position) {}

  private final class ObjectStreamParser extends PDFObjectStreamParser {

    private final Set<Long> numbers = new HashSet<>();

    ObjectStreamParser(COSStream stream, COSDocument document) throws IOException {
      super(stream, document);
    }

    /**
     * Lê cada objeto na posição que o cabeçalho do fluxo diz, e exige que ela seja a única leitura
     * possível: dois objetos não começam no mesmo lugar, nenhum entra no seguinte, e o índice que a
     * tabela de referências dá é o lugar do número no cabeçalho. Fora disso, alguns leitores
     * mostram um objeto, outros mostram outro, e o PDFBox troca por nulo um dos que estão no mesmo
     * lugar. As posições fora de ordem são aceitas.
     */
    Map<COSObjectKey, COSBase> contents(long container, int count, int first) throws IOException {
      List<Compressed> objects = new ArrayList<>();
      for (int index = 0; index < count; index++) {
        budget.compressedNumber();
        long number = readObjectNumber();
        long offset = readLong();
        if (!numbers.add(number) || offset < 0 || offset > Integer.MAX_VALUE) {
          throw malformed();
        }
        requireIndex(container, number, index);
        objects.add(new Compressed(number, first + offset));
      }
      if (source.getPosition() > first) {
        throw malformed();
      }
      objects.sort(Comparator.comparingLong(Compressed::position));
      Map<COSObjectKey, COSBase> contents = new HashMap<>();
      ObjectSyntax syntax = new ObjectSyntax(source, limits.depth());
      for (Compressed object : objects) {
        startAt(object.position());
        COSBase value = parseDirObject();
        if (value == null) {
          throw malformed();
        }
        long end = source.getPosition();
        requireSyntax(syntax, object.position(), end);
        source.seek(end);
        value.setDirect(false);
        contents.put(getObjectKey(object.number(), 0), value);
      }
      return contents;
    }

    private void requireIndex(long container, long number, int index) {
      Listed entry = listed.get(number);
      if (entry != null && entry.place() == -container && entry.index() != index) {
        throw malformed();
      }
    }

    /** A leitura anterior pode já ter passado de espaços que antecedem este objeto. */
    private void startAt(long position) throws IOException {
      long reached = source.getPosition();
      source.seek(position);
      while (source.getPosition() < reached) {
        if (!isWhitespace(source.read())) {
          throw malformed();
        }
      }
      source.seek(position);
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
   * O último {@code startxref} é o fim de uma das seções lidas, e depois dele o arquivo acaba. Com
   * outra coisa ali, alguns leitores partem de outra revisão do arquivo.
   */
  @Override
  protected COSDictionary retrieveTrailer() throws IOException {
    byte[] tail = new byte[(int) Math.min(length, TAIL)];
    source.seek(length - tail.length);
    source.readFully(tail);
    source.seek(0);
    int last = new String(tail, StandardCharsets.ISO_8859_1).lastIndexOf("startxref");
    if (last < 0) {
      throw malformed();
    }
    long start = length - tail.length + last;
    tableSyntax.requireEndOfFile(start);
    source.seek(0);
    COSDictionary trailer = super.retrieveTrailer();
    if (!sectionEnds.contains(start)) {
      throw malformed();
    }
    requireDeclaredTable();
    return trailer;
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
      if (!GENERAL_FILTERS.containsAll(filters)
          || !COSName.XREF.equals(stream.getItem(COSName.TYPE))
          || stream.getItem(COSName.FILTER) instanceof COSNull) {
        throw malformed();
      }
      ReferenceRows.requireCoherent(stream, length);
      requireStreamDelivered();
      // No arquivo híbrido as duas tabelas da seção não citam o mesmo número: os leitores divergem
      // sobre qual delas vale.
      inHybridStream = hybridStreamNext;
      hybridStreamNext = false;
      tableLength = declared;
      if (inHybridStream) {
        tableSyntax.requireStreamObject(hybridStream, declared);
      } else {
        tableNumbers.clear();
      }
    }
    measure(stream, filters);
    if (resolving == 0) {
      if (damaged) {
        throw malformed();
      }
      budget.referenceStream(buffered);
      expectRowsOf(stream);
    }
    source.seek(position);
    return stream;
  }

  /** Lê a tabela inteira para saber o que está livre, e a abre de novo para a entrega do PDFBox. */
  private void expectRowsOf(COSStream table) throws IOException {
    free.beforeStream();
    try (ReferenceRows rows = new ReferenceRows(table)) {
      for (Row row = rows.next(); row != null; row = rows.next()) {
        if (row.isFree()) {
          free.inStream(row.number());
        } else {
          undelivered++;
        }
      }
    }
    streamRows = new ReferenceRows(table);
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
