package io.github.okeimind.shared.pdf;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSDocument;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSObjectKey;
import org.jspecify.annotations.Nullable;

/**
 * Percorre tudo o que o documento alcança, à procura de referência que cada leitor resolve de um
 * jeito: a objeto que a tabela não lista e a objeto que uma revisão liberou.
 *
 * <p>O objeto liberado e ainda referenciado é recusado, com duas exceções, que alguns editores
 * deixam ao apagar uma anotação: a referência que vem só da árvore de estrutura e a que vem só da
 * lista de um campo de formulário que não é de assinatura. Nenhuma delas muda o que se desenha, se
 * executa ou se assina. Nesses casos o objeto é lido como nulo, e o valor antigo fica em {@link
 * #freed()}.
 *
 * <p>A exceção vale para o caminho, e não para o objeto: o que também é alcançado por outro lado é
 * percorrido de novo sem ela.
 */
final class DocumentWalk {

  private static final COSName SIGNATURE = COSName.SIG;

  /** Como o campo foi alcançado: o tipo que ele herda e se há um campo liberado acima dele. */
  private static final int COMMON = 0;

  private static final int SIGNED = 1;
  private static final int BELOW_FREED = 2;

  private final BoundedPdfParser parser;
  private final int depth;
  private final COSDocument objects;
  private final Map<COSObjectKey, Long> table;

  private final Set<Long> unlisted = new HashSet<>();
  private final Map<COSObjectKey, COSBase> freed = new LinkedHashMap<>();
  private final Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
  private final Map<COSBase, Integer> seenFields = new IdentityHashMap<>();
  private final Deque<COSBase> pending = new ArrayDeque<>();
  private final Deque<Field> fields = new ArrayDeque<>();

  /** O que só vale se nada mais alcançar: a árvore de estrutura e o conteúdo antigo dos campos. */
  private final Deque<COSBase> tolerant = new ArrayDeque<>();

  DocumentWalk(BoundedPdfParser parser, COSDocument objects, int depth) {
    this.parser = parser;
    this.depth = depth;
    this.objects = objects;
    this.table = objects.getXrefTable();
  }

  void run() {
    objects
        .getTrailer()
        .forEach((name, value) -> {
          if (COSName.ROOT.equals(name)) {
            visitCatalog(value);
          } else {
            push(pending, value);
          }
        });
    drain();
    while (!fields.isEmpty()) {
      visit(fields.pop());
      drain();
    }
    while (!tolerant.isEmpty()) {
      COSBase reference = tolerant.pop();
      COSBase value = old(reference);
      if (value instanceof COSDictionary field && isFreed(reference)) {
        requireCommon(field, COMMON);
      }
      if (value instanceof COSArray array && seen.add(array)) {
        array.forEach(item -> push(tolerant, item));
      } else if (value instanceof COSDictionary dictionary && seen.add(dictionary)) {
        dictionary.getValues().forEach(item -> push(tolerant, item));
      }
    }
  }

  /** Números dos objetos que o documento referencia e a tabela não lista. */
  Set<Long> unlisted() {
    return unlisted;
  }

  /** Valor antigo de cada objeto liberado que ainda é referenciado. */
  List<COSBase> freed() {
    return new ArrayList<>(freed.values());
  }

  private void drain() {
    while (!pending.isEmpty()) {
      COSBase value = live(pending.pop());
      if (value instanceof COSArray array && seen.add(array)) {
        array.forEach(item -> push(pending, item));
      } else if (value instanceof COSDictionary dictionary && seen.add(dictionary)) {
        visit(dictionary);
      }
    }
  }

  private void visit(COSDictionary dictionary) {
    boolean widget = COSName.WIDGET.equals(dictionary.getCOSName(COSName.SUBTYPE));
    dictionary.forEach((name, value) -> {
      if (widget && COSName.PARENT.equals(name)) {
        pushParent(value);
      } else {
        push(pending, value);
      }
    });
  }

  private void visitCatalog(@Nullable COSBase catalog) {
    if (!(live(catalog) instanceof COSDictionary entries)) {
      return;
    }
    entries.forEach((name, value) -> {
      if (COSName.STRUCT_TREE_ROOT.equals(name)) {
        push(tolerant, value);
      } else if (COSName.ACRO_FORM.equals(name)) {
        visitForm(value);
      } else if (COSName.OUTLINES.equals(name)) {
        visitOutlines(value);
      } else {
        push(pending, value);
      }
    });
  }

  private void visitForm(@Nullable COSBase form) {
    if (!(live(form) instanceof COSDictionary entries)) {
      push(pending, form);
      return;
    }
    entries.forEach((name, value) -> {
      if (COSName.FIELDS.equals(name)) {
        pushFields(value, COMMON);
      } else {
        push(pending, value);
      }
    });
  }

  /** O {@code /SE} de um item do sumário leva à árvore de estrutura, e não a algo que se mostra. */
  private void visitOutlines(@Nullable COSBase outlines) {
    Set<COSBase> items = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<COSDictionary> found = new ArrayDeque<>();
    pushItem(outlines, items, found);
    COSBase root = live(outlines);
    while (!found.isEmpty()) {
      COSDictionary item = found.pop();
      pushItem(item.getItem(COSName.FIRST), items, found);
      pushItem(item.getItem(COSName.NEXT), items, found);
    }
    for (COSBase item : items) {
      ((COSDictionary) item)
          .forEach((name, value) -> {
            if (COSName.SE.equals(name) && item != root) {
              push(tolerant, value);
            } else if (!items.contains(live(value))) {
              push(pending, value);
            }
          });
    }
  }

  private void pushItem(@Nullable COSBase value, Set<COSBase> items, Deque<COSDictionary> found) {
    if (!(live(value) instanceof COSDictionary item)) {
      push(pending, value);
    } else if (items.add(item)) {
      found.push(item);
    }
  }

  // Campos de formulário

  private void visit(Field field) {
    COSDictionary dictionary = field.dictionary();
    int state = field.state();
    COSBase type = old(dictionary.getItem(COSName.FT));
    if (type != null) {
      state = (state & BELOW_FREED) | (SIGNATURE.equals(type) ? SIGNED : COMMON);
    }
    if ((state & BELOW_FREED) != 0) {
      requireCommon(dictionary, state);
      pushFields(old(dictionary.getItem(COSName.KIDS)), state);
      return;
    }
    for (Map.Entry<COSName, COSBase> entry : dictionary.entrySet()) {
      if (COSName.KIDS.equals(entry.getKey())) {
        pushFields(entry.getValue(), state);
      } else if (COSName.PARENT.equals(entry.getKey())) {
        pushParent(entry.getValue());
      } else {
        push(pending, entry.getValue());
      }
    }
  }

  private void pushFields(@Nullable COSBase value, int state) {
    if (!(live(value) instanceof COSArray array)) {
      pushOther(value, state);
    } else if (firstTime(array, state)) {
      array.forEach(item -> pushField(item, state));
    }
  }

  /** O que não é campo segue o percurso comum, menos abaixo de um campo liberado. */
  private void pushOther(@Nullable COSBase value, int state) {
    if ((state & BELOW_FREED) == 0) {
      push(pending, value);
    }
  }

  private void pushField(@Nullable COSBase value, int state) {
    int reached = state;
    if (isFreed(value)) {
      reached |= BELOW_FREED;
      push(tolerant, value);
    }
    if (!(old(value) instanceof COSDictionary dictionary)) {
      pushOther(value, reached);
    } else if (firstTime(dictionary, reached)) {
      fields.push(new Field(dictionary, reached));
    }
  }

  /** O campo de cima dá o tipo e o valor ao de baixo, e por isso não pode ter sido liberado. */
  private void pushParent(@Nullable COSBase value) {
    if (live(value) instanceof COSDictionary) {
      pushField(value, COMMON);
    }
  }

  private boolean firstTime(COSBase value, int state) {
    int before = seenFields.getOrDefault(value, 0);
    int bit = 1 << state;
    seenFields.put(value, before | bit);
    return (before & bit) == 0;
  }

  /** Um campo de assinatura que só alguns leitores veem mudaria a contagem de assinaturas. */
  private void requireCommon(COSDictionary field, int state) {
    COSBase type = (state & SIGNED) != 0 ? SIGNATURE : null;
    COSBase above = field;
    for (int level = 0; type == null && above instanceof COSDictionary node; level++) {
      if (level > depth) {
        throw ValueBudget.exceeded();
      }
      type = old(node.getItem(COSName.FT));
      COSBase parent = node.getItem(COSName.PARENT);
      above = old(parent == null ? node.getItem(COSName.P) : parent);
    }
    if (SIGNATURE.equals(type)) {
      throw new PdfRefusedException(PdfRefusal.HIDDEN_OBJECT);
    }
  }

  // Referências

  private boolean isFreed(@Nullable COSBase value) {
    return value instanceof COSObject reference && parser.isFreed(reference.getKey());
  }

  /** O valor, com a recusa do objeto liberado. */
  private @Nullable COSBase live(@Nullable COSBase value) {
    if (isFreed(value)) {
      throw new PdfRefusedException(PdfRefusal.HIDDEN_OBJECT);
    }
    return old(value);
  }

  /** O valor, ou o antigo se o objeto foi liberado. */
  private @Nullable COSBase old(@Nullable COSBase value) {
    if (!(value instanceof COSObject reference)) {
      return value;
    }
    COSObjectKey key = reference.getKey();
    if (!table.containsKey(key)) {
      unlisted.add(key.getNumber());
      return null;
    }
    if (!parser.isFreed(key)) {
      return reference.getObject();
    }
    COSBase before = parser.freedValue(key);
    if (before != null) {
      freed.put(key, before);
    }
    return before;
  }

  /** Só o que leva a outro valor, para a pilha não crescer com os números e os nomes. */
  private static void push(Deque<COSBase> pending, @Nullable COSBase value) {
    if (value instanceof COSObject || value instanceof COSArray || value instanceof COSDictionary) {
      pending.push(value);
    }
  }

  private record Field(COSDictionary dictionary, int state) {}
}
