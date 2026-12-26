package io.github.okeimind.shared.pdf;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSDocument;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessStreamCache.StreamCacheCreateFunction;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.jspecify.annotations.Nullable;

/**
 * PDF aberto com {@link PdfLimits}. Os limites valem na abertura e em toda leitura posterior de
 * objeto, porque o PDFBox lê sob demanda; qualquer uso do documento pode sair com {@link
 * PdfRefusedException}. Ficam fora os pixels das imagens DCT, JPX, JBIG2 e CCITT, que esta classe
 * não decodifica, e o que o chamador fizer com os bytes já decodificados.
 *
 * <p>A leitura é estrita: um arquivo que o PDFBox só abriria com reparo é recusado.
 */
public final class BoundedPdf implements AutoCloseable {

  private final BoundedPdfParser parser;
  private final PDDocument document;
  private final RandomAccessRead content;
  private final PdfLimits limits;
  private @Nullable List<COSBase> freed;
  private final AtomicBoolean closed = new AtomicBoolean();

  private BoundedPdf(
      BoundedPdfParser parser, PDDocument document, RandomAccessRead content, PdfLimits limits) {
    this.parser = parser;
    this.document = document;
    this.content = content;
    this.limits = limits;
  }

  /**
   * Abre o PDF. O conteúdo passa a ser do documento e é fechado com ele, ou aqui mesmo na recusa.
   *
   * @throws PdfRefusedException se o arquivo for recusado
   * @throws PdfBusyException se a limpeza da memória dos nomes esperou demais; o arquivo não foi
   *     lido
   * @throws IOException se o começo do conteúdo não puder ser lido
   */
  public static BoundedPdf open(
      RandomAccessRead content,
      PdfLimits limits,
      StreamCacheCreateFunction cache,
      NameCleanup cleanup)
      throws IOException {
    return open(content, limits, cache, () -> ParsedNames.SHARED.open(cleanup));
  }

  /**
   * Abre outro PDF enquanto este segue aberto, sem esperar a limpeza da memória dos nomes, que
   * depende do fechamento deste. Vale para uma revisão do mesmo arquivo.
   *
   * @throws PdfRefusedException se o arquivo for recusado
   * @throws IOException se o começo do conteúdo não puder ser lido
   */
  public BoundedPdf openInside(
      RandomAccessRead content, PdfLimits limits, StreamCacheCreateFunction cache)
      throws IOException {
    return open(
        content,
        limits,
        cache,
        () -> {
          if (closed.get()) {
            throw new IllegalStateException("The outer PDF is closed");
          }
          ParsedNames.SHARED.openInside();
        });
  }

  private static BoundedPdf open(
      RandomAccessRead content, PdfLimits limits, StreamCacheCreateFunction cache, Runnable count)
      throws IOException {
    boolean opened = false;
    try {
      count.run();
    } catch (RuntimeException e) {
      content.close();
      throw e;
    }
    try {
      requireHeader(content);
      BoundedPdf pdf = parse(content, limits, cache);
      opened = true;
      return pdf;
    } finally {
      if (!opened) {
        try {
          content.close();
        } finally {
          ParsedNames.SHARED.close();
        }
      }
    }
  }

  private static BoundedPdf parse(
      RandomAccessRead content, PdfLimits limits, StreamCacheCreateFunction cache) {
    try {
      BoundedPdfParser parser = new BoundedPdfParser(content, limits, cache);
      return new BoundedPdf(parser, parser.parse(false), content, limits);
    } catch (PdfRefusedException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw new PdfRefusedException(PdfRefusal.MALFORMED);
    }
  }

  private static void requireHeader(RandomAccessRead content) throws IOException {
    for (char expected : new char[] {'%', 'P', 'D', 'F', '-'}) {
      if (content.read() != expected) {
        throw new PdfRefusedException(PdfRefusal.NOT_PDF);
      }
    }
    content.seek(0);
  }

  /**
   * Confere o arquivo inteiro: lê todos os objetos da tabela de referências, e assim mede cada
   * fluxo, e percorre tudo o que o documento alcança. Só depois disto o arquivo todo passou pelos
   * limites.
   *
   * <p>Uma referência a objeto que não existe vale nulo, como manda o formato. Se o objeto está no
   * corpo do arquivo e só falta na tabela, o arquivo é recusado: um leitor que procura objetos no
   * corpo mostraria conteúdo que esta leitura não viu. O objeto que uma revisão liberou e que ainda
   * é referenciado é recusado pelo mesmo motivo, com as exceções de {@link DocumentWalk}. Também é
   * recusado o número de objeto que está em dois fluxos de objetos da mesma revisão.
   *
   * @throws PdfRefusedException se o arquivo for recusado
   * @throws IOException se o conteúdo não puder ser lido
   */
  public void checkWholeFile() throws IOException {
    COSDocument objects = document.getDocument();
    for (COSObjectKey key : List.copyOf(objects.getXrefTable().keySet())) {
      objects.getObjectFromPool(key).getObject();
    }
    requireEachCompressedNumberOnce();
    DocumentWalk walk = new DocumentWalk(parser, objects, limits.depth());
    walk.run();
    if (ObjectHeaders.anyIn(content, walk.unlisted())) {
      throw new PdfRefusedException(PdfRefusal.HIDDEN_OBJECT);
    }
    freed = walk.freed();
  }

  /**
   * Valor antigo de cada objeto que uma revisão liberou e que a árvore de estrutura ou um campo
   * comum ainda referencia. No documento essas referências valem nulo. Só a conferência de conteúdo
   * ativo usa esta lista, porque um leitor que siga o objeto antigo executaria a ação dele.
   *
   * @throws IllegalStateException se o arquivo não passou por {@link #checkWholeFile}
   */
  public List<COSBase> freedObjects() {
    if (freed == null) {
      throw new IllegalStateException("The whole file has not been checked");
    }
    return freed;
  }

  /** Aqui a {@link IOException} é do arquivo, e não da leitura dele. */
  private void requireEachCompressedNumberOnce() {
    try {
      parser.requireEachCompressedNumberOnce();
    } catch (IOException e) {
      throw new PdfRefusedException(PdfRefusal.MALFORMED);
    }
  }

  /** Documento do PDFBox, para percorrer ou desenhar. Quem fecha é esta classe. */
  public PDDocument document() {
    return document;
  }

  /**
   * Páginas na ordem do documento, por percurso da árvore, que precisa estar escrita como na norma:
   * o tipo de cada nó, o {@code /Parent} com o nó de cima e o {@code /Count} com as páginas que há
   * abaixo. Fora disso, há leitor que não abre o arquivo ou não mostra a página. Um nó alcançado
   * duas vezes e a árvore sem página também recusam o arquivo.
   */
  public List<COSDictionary> pages() {
    COSDictionary root =
        document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.PAGES);
    List<COSDictionary> pages = new ArrayList<>();
    Set<COSDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Node> nodes = new ArrayList<>();
    Deque<Node> pending = new ArrayDeque<>();
    pending.push(new Node(require(root), null));
    while (!pending.isEmpty()) {
      Node node = pending.pop();
      if (!seen.add(node.dictionary)) {
        throw new PdfRefusedException(PdfRefusal.MALFORMED);
      }
      if (node.depth > limits.depth()) {
        throw new PdfRefusedException(PdfRefusal.LIMIT_EXCEEDED);
      }
      if (node.isPage()) {
        if (pages.size() == limits.pages()) {
          throw new PdfRefusedException(PdfRefusal.LIMIT_EXCEEDED);
        }
        pages.add(node.dictionary);
        node.countUp();
      } else {
        nodes.add(node);
        pushKids(node, pending);
      }
    }
    if (pages.isEmpty() || !nodes.stream().allMatch(Node::hasItsCount)) {
      throw new PdfRefusedException(PdfRefusal.MALFORMED);
    }
    return pages;
  }

  private static void pushKids(Node node, Deque<Node> pending) {
    COSArray kids = node.dictionary.getCOSArray(COSName.KIDS);
    if (kids == null) {
      throw new PdfRefusedException(PdfRefusal.MALFORMED);
    }
    for (int i = kids.size() - 1; i >= 0; i--) {
      pending.push(new Node(require(kids.getObject(i)), node));
    }
  }

  private static COSDictionary require(@Nullable COSBase value) {
    if (value instanceof COSDictionary dictionary) {
      return dictionary;
    }
    throw new PdfRefusedException(PdfRefusal.MALFORMED);
  }

  /** Se o documento ainda não foi fechado. */
  public boolean isOpen() {
    return !closed.get();
  }

  /** Fecha o documento e o conteúdo, e devolve a memória dos nomes lidos. */
  @Override
  public void close() throws IOException {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    try {
      document.close();
    } finally {
      ParsedNames.SHARED.close();
    }
  }

  /** Memória dos nomes lidos por todos os documentos do processo. */
  public static NameMemory nameMemory() {
    return ParsedNames.SHARED.memory();
  }

  /** Um nó da árvore de páginas, conferido com o de cima. */
  private static final class Node {

    private final COSDictionary dictionary;
    private final @Nullable Node above;
    private final int depth;
    private int pages;

    Node(COSDictionary dictionary, @Nullable Node above) {
      this.dictionary = dictionary;
      this.above = above;
      this.depth = above == null ? 1 : above.depth + 1;
      if (dictionary.getDictionaryObject(COSName.PARENT)
          != (above == null ? null : above.dictionary)) {
        throw new PdfRefusedException(PdfRefusal.MALFORMED);
      }
    }

    boolean isPage() {
      COSName type = dictionary.getCOSName(COSName.TYPE);
      boolean page = !dictionary.containsKey(COSName.KIDS);
      if (!(page ? COSName.PAGE : COSName.PAGES).equals(type)) {
        throw new PdfRefusedException(PdfRefusal.MALFORMED);
      }
      return page;
    }

    void countUp() {
      for (Node node = above; node != null; node = node.above) {
        node.pages++;
      }
    }

    boolean hasItsCount() {
      return dictionary.getDictionaryObject(COSName.COUNT) instanceof COSInteger count
          && count.longValue() == pages;
    }
  }
}
