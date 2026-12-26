package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.apache.pdfbox.pdmodel.PDPage;
import org.jspecify.annotations.Nullable;

/**
 * Corpus de PDFs fora da árvore, no diretório da propriedade {@value #PROPERTY}. Cada subdiretório
 * é um grupo, em geral um produtor. Os arquivos de apoio são tabelas separadas por tabulação:
 *
 * <ul>
 *   <li>{@code classificacao.tsv}: o SHA-256 do arquivo recusado, ou {@code grupo:nome}, a classe
 *       ({@code ambiguo}, {@code hostil} ou {@code legitimo}) e a decisão. Um arquivo legítimo só
 *       pode ser recusado com a decisão escrita;
 *   <li>{@code produtores.tsv}: o grupo de cada produtor do caso de uso e {@code medido} ou {@code
 *       nao-medido};
 *   <li>{@code relatorio.tsv}: escrito por {@link #writeReport}.
 * </ul>
 */
final class PdfCorpus {

  static final String PROPERTY = "okei.pdf.corpus";
  static final String REPORT = "relatorio.tsv";
  static final String PRODUCERS = "produtores.tsv";
  static final String REPORT_HEADER = "grupo\tarquivos\taceitos\trecusados\tmotivos";
  static final int FEWEST_PER_PRODUCER = 20;

  /** Contagem de um grupo. */
  static final class Group {
    int files;
    int accepted;
    final Map<String, Integer> refusals = new TreeMap<>();

    int refused() {
      return refusals.values().stream().mapToInt(Integer::intValue).sum();
    }
  }

  private final Path directory;
  private final Map<String, String> decisions = new HashMap<>();
  final Map<String, Group> groups = new TreeMap<>();
  final List<String> problems = new ArrayList<>();

  PdfCorpus(Path directory) throws IOException {
    this.directory = directory;
    for (String[] row : rows(directory.resolve("classificacao.tsv"))) {
      boolean decided =
          row.length > 1
              && (row[1].equals("ambiguo")
                  || row[1].equals("hostil")
                  || (row[1].equals("legitimo") && row.length > 2 && !row[2].isBlank()));
      if (decided) {
        decisions.put(row[0], row[1]);
      }
    }
  }

  static @Nullable Path configured() {
    String directory = System.getProperty(PROPERTY);
    return directory == null || directory.isBlank() ? null : Path.of(directory);
  }

  static List<String[]> rows(Path file) throws IOException {
    if (!Files.exists(file)) {
      return List.of();
    }
    return Files.readAllLines(file).stream()
        .filter(line -> !line.isBlank())
        .map(line -> line.split("\t"))
        .toList();
  }

  List<Path> groupDirectories() throws IOException {
    try (Stream<Path> children = Files.list(directory)) {
      return children.filter(Files::isDirectory).sorted().toList();
    }
  }

  /** Abre cada arquivo pelas duas entradas da porta e anota o que elas fizeram diferente. */
  void measure() throws IOException {
    PdfGate gate = TestPdfGate.gate(1);
    for (Path group : groupDirectories()) {
      Group count = groups.computeIfAbsent(group.getFileName().toString(), name -> new Group());
      try (Stream<Path> files = Files.walk(group, FileVisitOption.FOLLOW_LINKS)) {
        for (Path file : (Iterable<Path>) files.filter(PdfCorpus::isPdf).sorted()::iterator) {
          count.files++;
          measure(gate, count, group, file);
        }
      }
    }
  }

  private static boolean isPdf(Path file) {
    return Files.isRegularFile(file) && file.getFileName().toString().endsWith(".pdf");
  }

  private void measure(PdfGate gate, Group count, Path group, Path file) throws IOException {
    String sha256;
    try (OwnedPdfSource source = intake(file).finish()) {
      sha256 = Digests.sha256(source);
    } catch (PdfRefusedException e) {
      count.refusals.merge("SIZE", 1, Integer::sum);
      return;
    }
    String admitted;
    try (PdfUse use = gate.enter();
        CheckedPdf pdf = use.admit(intake(file), TestPdfGate.CEILINGS)) {
      try {
        admitted = contents(pdf);
      } catch (PdfRefusedException e) {
        problems.add(sha256 + " was admitted and refused later: " + e.refusal());
        return;
      }
      count.accepted++;
    } catch (PdfRefusedException e) {
      count.refusals.merge(e.refusal().name(), 1, Integer::sum);
      if (!decisions.containsKey(sha256)
          && !decisions.containsKey("grupo:" + group.getFileName())) {
        problems.add(
            sha256
                + " of "
                + group.getFileName()
                + " was refused without a decision: "
                + e.refusal());
      }
      return;
    }
    try (PdfUse use = gate.enter();
        CheckedPdf pdf = use.reopen(intake(file), sha256, TestPdfGate.CEILINGS)) {
      if (!contents(pdf).equals(admitted)) {
        problems.add(sha256 + " has other contents when reopened");
      }
    } catch (PdfRefusedException e) {
      problems.add(sha256 + " was admitted and refused when reopened: " + e.refusal());
    }
  }

  private static PdfIntake intake(Path file) throws IOException {
    PdfIntake intake = PdfIntake.toTempFile(TestPdfGate.MAX_BYTES);
    try {
      Files.copy(file, intake.output());
      return intake;
    } catch (PdfRefusedException e) {
      intake.close();
      throw e;
    }
  }

  /** O que as páginas mostram, resumido. Só a recusa da porta passa; erro de conteúdo não. */
  private static String contents(CheckedPdf pdf) throws IOException {
    CRC32 digest = new CRC32();
    int pages = 0;
    for (var page : pdf.pages()) {
      pages++;
      try (InputStream content = new PDPage(page).getContents()) {
        byte[] block = new byte[1 << 14];
        for (int read = content.read(block); read >= 0; read = content.read(block)) {
          digest.update(block, 0, read);
        }
      }
    }
    return pages + ":" + digest.getValue();
  }

  void writeReport() throws IOException {
    StringBuilder report = new StringBuilder(REPORT_HEADER).append('\n');
    groups.forEach((name, group) ->
        report
            .append(name)
            .append('\t')
            .append(group.files)
            .append('\t')
            .append(group.accepted)
            .append('\t')
            .append(group.refused())
            .append('\t')
            .append(group.refusals.isEmpty() ? "-" : group.refusals.toString())
            .append('\n'));
    Files.writeString(directory.resolve(REPORT), report);
  }

  /** O que falta no relatório para ele valer como medida. */
  List<String> reportProblems() throws IOException {
    List<String> missing = new ArrayList<>();
    List<String[]> report = rows(directory.resolve(REPORT));
    if (report.isEmpty() || !String.join("\t", report.getFirst()).equals(REPORT_HEADER)) {
      return List.of("no report");
    }
    Map<String, Integer> files = new HashMap<>();
    for (String[] row : report.subList(1, report.size())) {
      if (row.length != 5
          || Integer.parseInt(row[1]) != Integer.parseInt(row[2]) + Integer.parseInt(row[3])) {
        missing.add("the counts do not match: " + row[0]);
      }
      files.put(row[0], Integer.parseInt(row[1]));
    }
    for (Path group : groupDirectories()) {
      if (!files.containsKey(group.getFileName().toString())) {
        missing.add("not in the report: " + group.getFileName());
      }
    }
    List<String[]> producers = rows(directory.resolve(PRODUCERS));
    if (producers.isEmpty()) {
      missing.add("no list of producers");
    }
    for (String[] producer : producers) {
      boolean declared = producer.length > 1 && producer[1].equals("nao-medido");
      if (!declared && files.getOrDefault(producer[0], 0) < FEWEST_PER_PRODUCER) {
        missing.add("too few files: " + producer[0]);
      }
    }
    return missing;
  }
}
