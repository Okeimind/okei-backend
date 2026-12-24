package io.github.okeimind.api.contract;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * O changelog do contrato, lido de {@code docs/api/CHANGELOG.md}: um título, o parágrafo do formato
 * e as entradas datadas, da mais recente para a mais antiga. A leitura junta os problemas de
 * formato, com o número da linha.
 *
 * @param entries as entradas, na ordem do arquivo
 * @param problems o que está fora do formato, vazio quando o arquivo está certo
 */
record Changelog(List<Entry> entries, List<String> problems) {

  /** Caminho do changelog, relativo à raiz do repositório. */
  static final String LOCATION = "docs/api/CHANGELOG.md";

  /** Tipo da linha que registra uma quebra. */
  static final String INCOMPATIBLE = "Incompatível";

  private static final Set<String> TYPES =
      Set.of("Adicionado", "Alterado", "Removido", INCOMPATIBLE);

  private static final String NOTICE = "Aviso ao integrador:";

  private static final Pattern ITEM = Pattern.compile("- ([^:`]+):(.*)");
  private static final Pattern NAME = Pattern.compile("`([^`\\s]+)`");

  /** Comentário e bloco de código escondem ou desfiguram as entradas na página publicada. */
  private static final Pattern HIDDEN = Pattern.compile("<!--|^\\s*(```|~~~)");

  /** Uma data e as linhas dela. O texto é o do arquivo, para o histórico ser comparado inteiro. */
  record Entry(String date, List<Item> items) {}

  /**
   * Uma mudança.
   *
   * @param lines as linhas do arquivo, sem o espaço do fim
   * @param notices as datas do aviso ao integrador, uma por linha de aviso com data do calendário
   */
  record Item(String type, List<String> lines, List<LocalDate> notices) {

    boolean noticed() {
      return !notices.isEmpty();
    }

    /** Os nomes entre crases. */
    Set<String> names() {
      Set<String> names = new LinkedHashSet<>();
      Matcher name = NAME.matcher(String.join(" ", lines));
      while (name.find()) {
        names.add(name.group(1));
      }
      return names;
    }
  }

  static Changelog parse(String text) {
    return new Reader(text.lines().map(String::stripTrailing).toList()).read();
  }

  /**
   * As datas que não podem estar certas no dia do build, em UTC. A entrada tem um dia de folga,
   * pelo fuso de quem escreve: uma no futuro obrigaria todas as seguintes a ter data igual ou
   * maior. O aviso já foi dado, então a data dele vai da primeira entrada do changelog à da própria
   * entrada.
   */
  List<String> dateProblems(Clock clock) {
    LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    List<String> found = new ArrayList<>();
    LocalDate first =
        entries.isEmpty() ? today : Reader.date(entries.getLast().date()).orElse(today);
    for (Entry entry : entries) {
      Optional<LocalDate> day = Reader.date(entry.date());
      if (day.filter(today.plusDays(1)::isBefore).isPresent()) {
        found.add("the entry " + entry.date() + " is in the future");
      }
      for (LocalDate notice : entry.items().stream().flatMap(i -> i.notices().stream()).toList()) {
        String at = "the notice " + notice + " of the entry " + entry.date();
        if (notice.isAfter(today)) {
          found.add(at + " is in the future");
        }
        if (day.filter(notice::isAfter).isPresent()) {
          found.add(at + " is after the entry");
        }
        if (notice.isBefore(first)) {
          found.add(at + " is before the first entry of the changelog");
        }
      }
    }
    return found;
  }

  /** Leitura linha a linha. */
  private static final class Reader {

    private final List<String> lines;
    private final List<Entry> entries = new ArrayList<>();
    private final List<String> problems = new ArrayList<>();
    private int number;

    Reader(List<String> lines) {
      this.lines = lines;
    }

    Changelog read() {
      if (lines.isEmpty() || !lines.getFirst().startsWith("# ")) {
        problems.add("line 1: the file must start with the title");
      }
      boolean described = false;
      for (number = 1; number <= lines.size(); number++) {
        String line = lines.get(number - 1);
        if (HIDDEN.matcher(line).find()) {
          problem("comments and code blocks are not allowed");
        } else if (number > 1 && line.startsWith("#")) {
          title(line);
        } else if (!entries.isEmpty()) {
          inEntry(line);
        } else if (number > 1 && !line.isEmpty()) {
          described = true;
        }
      }
      closeEntry();
      if (!described) {
        problems.add("the paragraph that describes the format is missing");
      }
      if (entries.isEmpty()) {
        problems.add("no entry");
      }
      return new Changelog(List.copyOf(entries), List.copyOf(problems));
    }

    private void title(String line) {
      closeEntry();
      String date = line.startsWith("## ") ? line.substring(3) : "";
      Optional<LocalDate> day = date(date);
      if (day.isEmpty()) {
        problem("the title must be '## AAAA-MM-DD', with a date of the calendar");
      } else if (!entries.isEmpty()
          && date(entries.getLast().date()).filter(day.get()::isAfter).isPresent()) {
        problem("the entries must go from the newest to the oldest");
      }
      entries.add(new Entry(date, new ArrayList<>()));
    }

    private void closeEntry() {
      if (!entries.isEmpty() && entries.getLast().items().isEmpty()) {
        problem("the entry " + entries.getLast().date() + " has no line");
      }
    }

    private void inEntry(String line) {
      List<Item> items = entries.getLast().items();
      if (line.isEmpty()) {
        if (!items.isEmpty() && number < lines.size() && !lines.get(number).startsWith("#")) {
          problem("blank line inside an entry");
        }
      } else if (line.startsWith("- ")) {
        item(line, items);
      } else if (line.startsWith("  ") && !items.isEmpty()) {
        Item item = items.removeLast();
        List<String> all = new ArrayList<>(item.lines());
        all.add(line);
        List<LocalDate> notices = new ArrayList<>(item.notices());
        notice(line.strip(), item).ifPresent(notices::add);
        items.add(new Item(item.type(), all, notices));
      } else {
        problem("every line starts with '- ' and its type, or continues one with two spaces");
      }
    }

    private void item(String line, List<Item> items) {
      Matcher parts = ITEM.matcher(line);
      String type = parts.matches() ? parts.group(1) : "";
      if (!TYPES.contains(type)) {
        problem("the type must be Adicionado, Alterado, Removido or Incompatível");
      } else if (parts.group(2).isBlank()) {
        problem("the line has no text");
      } else if (!NAME.matcher(line + " " + continuation()).find()) {
        problem("the line must name the operation or the component between backticks");
      }
      items.add(new Item(type, List.of(line), List.of()));
    }

    /** As linhas que continuam a atual, juntas. */
    private String continuation() {
      StringBuilder text = new StringBuilder();
      for (int next = number; next < lines.size() && lines.get(next).startsWith("  "); next++) {
        text.append(lines.get(next));
      }
      return text.toString();
    }

    /** A linha do aviso, só no tipo que registra quebra e com data do calendário. */
    private Optional<LocalDate> notice(String line, Item item) {
      if (!line.startsWith(NOTICE)) {
        return Optional.empty();
      }
      if (!item.type().equals(INCOMPATIBLE)) {
        problem("only an " + INCOMPATIBLE + " line takes the notice to the integrator");
        return Optional.empty();
      }
      Optional<LocalDate> day = date(line.substring(NOTICE.length()).strip());
      if (day.isEmpty()) {
        problem("the notice to the integrator must have a date of the calendar");
      }
      return day;
    }

    private static Optional<LocalDate> date(String text) {
      if (!text.matches("\\d{4}-\\d{2}-\\d{2}")) {
        return Optional.empty();
      }
      try {
        return Optional.of(LocalDate.parse(text));
      } catch (DateTimeParseException invalid) {
        return Optional.empty();
      }
    }

    private void problem(String text) {
      problems.add("line " + number + ": " + text);
    }
  }
}
