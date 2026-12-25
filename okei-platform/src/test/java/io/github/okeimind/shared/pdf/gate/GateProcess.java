package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

/**
 * Processo filho com heap limitada, para os testes de memória. Escreve como terminou e o pico de
 * heap em MiB. Os modos {@code library} e {@code lenient} usam o PDFBox puro, para o teste provar
 * que o arquivo derruba quem não passa pela porta.
 */
public final class GateProcess {

  private GateProcess() {}

  /** Roda um modo com {@code heap} MiB e devolve o que ele escreveu. */
  static String run(int heap, String mode, Object... arguments)
      throws IOException, InterruptedException {
    ProcessBuilder command =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + heap + "m",
                "-XX:+UseSerialGC",
                "-Dorg.apache.commons.logging.Log=org.apache.commons.logging.impl.NoOpLog",
                "-cp",
                System.getProperty("java.class.path"),
                GateProcess.class.getName(),
                mode)
            .redirectError(ProcessBuilder.Redirect.DISCARD);
    for (Object argument : arguments) {
      command.command().add(argument.toString());
    }
    File out = File.createTempFile("gate", ".out");
    Process process = command.redirectOutput(out).start();
    try {
      long start = System.nanoTime();
      assertThat(process.waitFor(150, java.util.concurrent.TimeUnit.SECONDS))
          .as("child process ended")
          .isTrue();
      String end = Files.readString(out.toPath(), StandardCharsets.UTF_8).strip();
      System.out.printf(
          "pdf-gate-process heap=%d mode=%s millis=%d end=%s%n",
          heap, mode, (System.nanoTime() - start) / 1_000_000, end);
      return end;
    } finally {
      process.destroyForcibly();
      Files.delete(out.toPath());
    }
  }

  public static void main(String[] args) throws Exception {
    String end;
    try {
      end =
          switch (args[0]) {
            case "library" -> library(Path.of(args[1]));
            case "lenient" -> lenient(Path.of(args[1]));
            case "admit" -> admit(TestPdfGate.gate(1), Path.of(args[1]));
            case "reopen" -> reopen(Path.of(args[1]));
            case "revision" -> revision(Path.of(args[1]), Long.parseLong(args[2]));
            case "callers" ->
                callers(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Path.of(args[3]));
            case "names" -> names(Integer.parseInt(args[1]));
            default -> throw new IllegalArgumentException(args[0]);
          };
    } catch (PdfRefusedException e) {
      end = e.refusal().name();
    } catch (OutOfMemoryError e) {
      end = "OutOfMemoryError";
    }
    System.out.println(end + " " + peak());
  }

  private static long peak() {
    long peak = 0;
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() == MemoryType.HEAP) {
        peak += pool.getPeakUsage().getUsed();
      }
    }
    return peak >> 20;
  }

  /** O PDFBox em modo estrito, sem nenhum limite daqui. */
  private static String library(Path file) throws IOException {
    try (var content = new RandomAccessReadBufferedFile(file.toFile());
        PDDocument document =
            new PDFParser(content, "", null, null, IOUtils.createTempFileOnlyStreamCache())
                .parse(false)) {
      for (COSObjectKey key : document.getDocument().getXrefTable().keySet()) {
        document.getDocument().getObjectFromPool(key).getObject();
      }
      return read(document);
    }
  }

  private static String lenient(Path file) throws IOException {
    try (PDDocument document = Loader.loadPDF(file.toFile())) {
      return read(document);
    }
  }

  private static String admit(PdfGate gate, Path file) throws IOException {
    try (PdfUse use = gate.enter();
        CheckedPdf pdf = use.admit(intake(file), TestPdfGate.CEILINGS)) {
      return read(pdf.document());
    }
  }

  /** Reabre sem o percurso e só então lê as páginas: os limites ainda precisam valer. */
  private static String reopen(Path file) throws Exception {
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
    try (PdfUse use = TestPdfGate.gate(1).enter();
        CheckedPdf pdf =
            use.reopen(intake(file), HexFormat.of().formatHex(digest), TestPdfGate.CEILINGS)) {
      System.out.print("open ");
      return read(pdf.document());
    }
  }

  /** O documento e uma revisão dele, abertos ao mesmo tempo. */
  private static String revision(Path file, long length) throws IOException {
    try (PdfUse use = TestPdfGate.gate(1).enter();
        CheckedPdf pdf = use.admit(intake(file), TestPdfGate.CEILINGS);
        BoundedPdf revision = pdf.openRevision(length)) {
      return read(pdf.document()) + " and " + read(revision.document());
    }
  }

  private static PdfIntake intake(Path file) throws IOException {
    PdfIntake intake = PdfIntake.toTempFile(TestPdfGate.MAX_BYTES);
    Files.copy(file, intake.output());
    return intake;
  }

  private static String read(PDDocument document) throws IOException {
    for (PDPage page : document.getPages()) {
      if (page.hasContents()) {
        page.getContentsForRandomAccess().close();
      }
    }
    return "opened " + document.getNumberOfPages();
  }

  /** Várias chamadas ao mesmo tempo; a recusada tenta de novo até entrar. */
  private static String callers(int permits, int callers, Path file) throws Exception {
    PdfGate gate = TestPdfGate.gate(permits);
    ExecutorService threads = Executors.newFixedThreadPool(callers);
    try {
      Callable<Integer> caller =
          () -> {
            for (int refused = 0; ; refused++) {
              try {
                admit(gate, file);
                return refused;
              } catch (PdfBusyException e) {
                Thread.sleep(20);
              } catch (OutOfMemoryError e) {
                // Sem isto as outras chamadas disputam por minutos a heap que sobrou.
                System.out.println("OutOfMemoryError");
                System.out.flush();
                Runtime.getRuntime().halt(1);
              }
            }
          };
      int refused = 0;
      for (Future<Integer> done :
          threads.invokeAll(IntStream.range(0, callers).mapToObj(i -> caller).toList())) {
        try {
          refused += done.get();
        } catch (java.util.concurrent.ExecutionException e) {
          return e.getCause().getClass().getSimpleName();
        }
      }
      return refused > 0 ? "all opened, some refused first" : "all opened";
    } finally {
      threads.shutdownNow();
    }
  }

  /** Arquivos em sequência, cada um com nomes só dele, e o que sobra na heap no fim, em MiB. */
  private static String names(int files) throws IOException {
    PdfGate gate = TestPdfGate.gate(1);
    for (int i = 0; i < files; i++) {
      try (PdfUse use = gate.enter();
          CheckedPdf pdf =
              use.admit(
                  TestPdfGate.inMemory(HostilePdfs.ownNames("n" + i + "x", 5000)),
                  TestPdfGate.CEILINGS)) {
        pdf.pages();
      }
    }
    System.gc();
    Runtime runtime = Runtime.getRuntime();
    long retained = (runtime.totalMemory() - runtime.freeMemory()) >> 20;
    return "retained " + retained + " cleanups " + BoundedPdf.nameMemory().cleanups();
  }
}
