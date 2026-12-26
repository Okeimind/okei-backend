package io.github.okeimind.shared.pdf;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.function.IntPredicate;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.RandomAccessRead;
import org.jspecify.annotations.Nullable;

/**
 * Quanto um arquivo ocupa na heap, estimado valor a valor. Cada um soma um custo pelo tipo antes de
 * ser criado, e o arquivo é recusado quando a soma passa de {@link PdfLimits#memory()}.
 *
 * <p>Os custos são o maior tamanho real por valor medido na versão atual do PDFBox, arredondado
 * para cima, com as coleções do {@link BoundedPdfParser} e do {@link BoundedPdf} dentro. O {@code
 * PdfMemoryEstimateIT} abre o pior arquivo de cada tipo com a heap no piso.
 */
final class ValueBudget {

  /** Lugar no vetor de fora ou no dicionário, com a folga de quando ele cresce. */
  private static final int SLOT = 10;

  /** Vetor com a lista já criada, e o lugar dele no percurso do documento. */
  private static final int ARRAY = 176;

  /** Dicionário com o mapa já criado, e o lugar dele no percurso do documento. */
  private static final int DICTIONARY = 240;

  private static final int PAIR = 42;
  private static final int INTEGER = 36;

  /** O PDFBox tem um objeto só para cada inteiro de zero até o anterior a este. */
  private static final int UNSHARED = 257;

  private static final int REAL = 88;
  private static final int STRING = 48;
  private static final int NAME = 208;

  /** Referência a um objeto que a tabela não lista: as outras já estão em {@link #ENTRY}. */
  private static final int REFERENCE = 176;

  /** Entrada da tabela de referências, com o objeto que ela cria. */
  private static final int ENTRY = 488;

  /** Faixa de números livres, com o lugar dela nas duas coleções por que passa. */
  private static final int FREE_RANGE = 160;

  /** Lugar do objeto liberado nas coleções que o guardam. */
  private static final int FREED = 160;

  /** Lugar de um objeto no índice por posição, que só o arquivo sem algum {@code endobj} cria. */
  private static final int OFFSET = 80;

  private static final int SECTION = 1024;
  private static final int COMPRESSED = 200;
  private static final int STREAM = 160;

  /** Os conjuntos de números e de valores que cada fluxo de objetos cria, mesmo com um só. */
  private static final int OBJECT_STREAM = 480;

  /** Cópias do texto que coexistem enquanto o PDFBox o lê, por byte escrito no arquivo. */
  private static final int COPIES = 5;

  /** Se a tabela de referências lista o número com a geração. */
  interface Listed {
    boolean test(long number, int generation);
  }

  private final PdfLimits limits;
  private final Listed listed;
  private final Set<COSName> names = new HashSet<>();
  private long values;
  private long bytes;
  private @Nullable COSBase previous;
  private @Nullable COSBase last;
  private boolean nameIsValue;

  ValueBudget(PdfLimits limits, Listed listed) {
    this.limits = limits;
    this.listed = listed;
  }

  static PdfRefusedException exceeded() {
    return new PdfRefusedException(PdfRefusal.LIMIT_EXCEEDED);
  }

  static void requireNotInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw new PdfRefusedException(PdfRefusal.INTERRUPTED);
    }
  }

  /** Conta um valor lido. A quantidade só limita o tempo. */
  void count() {
    values++;
    if (values > limits.values()) {
      throw exceeded();
    }
    requireNotInterrupted();
  }

  private void add(long cost) {
    bytes += cost;
    require(0);
  }

  /** Recusa o arquivo se, com o que ele já ocupa, não cabe mais isto, que será descartado logo. */
  void require(long temporary) {
    if (bytes + temporary > limits.memory()) {
      throw exceeded();
    }
  }

  void entry() {
    count();
    add(ENTRY);
  }

  void offsets(int objects) {
    add((long) objects * OFFSET);
  }

  void freeRange() {
    add(FREE_RANGE);
  }

  void freed() {
    add(FREED);
  }

  void section() {
    add(SECTION);
  }

  void compressedNumber() {
    count();
    add(COMPRESSED);
  }

  void stream() {
    add(STREAM);
  }

  /** O conteúdo fica descomprimido só durante a leitura. */
  void objectStream(long decoded) {
    add(OBJECT_STREAM);
    require(decoded);
  }

  /**
   * O conteúdo decodificado da tabela em fluxo fica na heap enquanto as entradas são criadas, uma
   * vez para o PDFBox e outra para a conferência do que ele entrega.
   */
  void referenceStream(long decoded) {
    add(2 * decoded);
  }

  void array() {
    add(ARRAY);
    forgetNumbers();
  }

  void dictionary() {
    add(DICTIONARY);
    forgetNumbers();
  }

  private void forgetNumbers() {
    previous = null;
    last = null;
  }

  /** O valor que começa na posição atual, ainda não lido. O vetor e o dicionário somam depois. */
  void value(RandomAccessRead source) throws IOException {
    count();
    add(SLOT);
    int first = source.peek();
    nameIsValue = first == '/';
    if (first == '(' || first == '<') {
      long length = stringLength(source);
      if (length > 0) {
        require(length * COPIES);
        add(STRING + length);
      }
    } else if (isNumber(first)) {
      number(source);
    }
  }

  private void number(RandomAccessRead source) throws IOException {
    long start = source.getPosition();
    boolean real = false;
    int value = 0;
    int next = source.read();
    while (isNumber(next)) {
      real |= next == '.' || next == 'e' || next == 'E';
      boolean digit = next >= '0' && next <= '9';
      value = Math.min(digit ? value * 10 + next - '0' : UNSHARED, UNSHARED);
      next = source.read();
    }
    long length = source.getPosition() - start;
    source.seek(start);
    require(length * COPIES);
    if (real) {
      add(REAL + length);
    } else if (value == UNSHARED) {
      add(INTEGER);
    }
  }

  private static boolean isNumber(int character) {
    return (character >= '0' && character <= '9')
        || character == '-'
        || character == '+'
        || character == '.'
        || character == 'e'
        || character == 'E';
  }

  /** Bytes do texto até o fim dele, ou zero se for um dicionário. */
  private static long stringLength(RandomAccessRead source) throws IOException {
    long start = source.getPosition();
    int next = source.read() == '(' ? skipLiteral(source) : source.read();
    if (next == '<' && source.getPosition() == start + 2) {
      source.seek(start);
      return 0;
    }
    while (next != '>' && next != -1) {
      next = source.read();
    }
    long length = source.getPosition() - start;
    source.seek(start);
    return length;
  }

  /** Vai até o parêntese que fecha o texto. O PDFBox para nele ou antes. */
  private static int skipLiteral(RandomAccessRead source) throws IOException {
    int open = 1;
    int next = source.read();
    while (next != -1) {
      if (next == '\\') {
        source.read();
      } else if (next == '(') {
        open++;
      } else if (next == ')' && --open == 0) {
        return '>';
      }
      next = source.read();
    }
    return -1;
  }

  /** O valor que {@link #value} contou, já lido. */
  void read(@Nullable COSBase value) {
    previous = last;
    last = value;
  }

  /** A referência toma o lugar dos dois últimos números lidos, que são descartados. */
  void reference() {
    if (previous instanceof COSInteger number && last instanceof COSInteger generation) {
      bytes -= cost(number) + cost(generation);
      if (!listed.test(number.longValue(), generation.intValue())) {
        add(REFERENCE);
      }
      forgetNumbers();
    }
  }

  private static int cost(COSInteger number) {
    return number.longValue() >= UNSHARED ? INTEGER : 0;
  }

  /** O nome que começa na posição atual, ainda não lido. */
  void nameAhead(RandomAccessRead source, IntPredicate end) throws IOException {
    count();
    if (!nameIsValue) {
      forgetNumbers();
      add(PAIR);
    }
    nameIsValue = false;
    word(source, end);
  }

  /** O nome repetido no arquivo ocupa a memória uma vez só, e só a primeira conta. */
  void name(COSName name, long length) {
    if (names.add(name)) {
      add(NAME + 2 * length);
      ParsedNames.SHARED.read(1, length);
    }
  }

  /** O texto que começa na posição atual e será descartado. */
  void word(RandomAccessRead source, IntPredicate end) throws IOException {
    long start = source.getPosition();
    int next = source.read();
    if (next == '/') {
      next = source.read();
    }
    while (next != -1 && !end.test(next)) {
      next = source.read();
    }
    long length = source.getPosition() - start;
    source.seek(start);
    require(length * COPIES);
  }
}
