package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.NameCleanup;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.util.unit.DataSize;

/** A limpeza espera todo documento aberto, e a abertura nova espera a limpeza. */
@Timeout(120)
class PdfGateFairLockIT {

  private static final byte[] MANY_NAMES = HostilePdfs.ownNames("many", 20_000);
  private static final byte[] FEW_NAMES = HostilePdfs.ownNames("few", 5);

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ExecutorService threads = Executors.newCachedThreadPool();

  @AfterEach
  void stop() {
    threads.shutdownNow();
    assertThat(BoundedPdf.nameMemory().openDocuments()).isZero();
  }

  private PdfGate gate(Duration longestWait) {
    PdfGateSettings settings =
        new PdfGateSettings(
            "test",
            DataSize.ofMegabytes(160),
            5_000_000,
            new NameCleanup(1 << 20, longestWait),
            4,
            DataSize.ofMegabytes(1));
    return new PdfGate(settings, new PdfGateMetrics(registry, settings.cleanup()));
  }

  private static CheckedPdf admit(PdfUse use, byte[] content) throws IOException {
    return use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS);
  }

  private static void assertNames(CheckedPdf pdf, String prefix, int count) {
    COSArray names =
        (COSArray)
            pdf.document().getDocument().getObjectFromPool(new COSObjectKey(4, 0)).getObject();
    assertThat(names.size()).isEqualTo(count);
    for (int i = 0; i < count; i++) {
      assertThat(names.get(i)).isEqualTo(COSName.getPDFName(prefix + i));
    }
    assertThat(pdf.document().getDocumentCatalog().getCOSObject().getItem(COSName.TYPE))
        .isEqualTo(COSName.CATALOG);
  }

  @Test
  void aDocumentStaysReadableWhenAnotherOneCloses() throws IOException {
    PdfGate gate = gate(Duration.ofSeconds(5));
    long before = BoundedPdf.nameMemory().cleanups();
    try (PdfUse first = gate.enter();
        CheckedPdf stays = admit(first, FEW_NAMES)) {
      try (PdfUse second = gate.enter()) {
        admit(second, MANY_NAMES).close();
      }
      assertThat(BoundedPdf.nameMemory().cleanups()).isEqualTo(before);
      assertNames(stays, "few", 5);
    }
    assertThat(BoundedPdf.nameMemory().cleanups()).isEqualTo(before + 1);
  }

  /** Quem chega depois da pendência entra atrás da limpeza, e não ao lado do aberto. */
  @Test
  void newOpeningsWaitForThePendingCleanupAndThenGoOn() throws Exception {
    PdfGate gate = gate(Duration.ofSeconds(5));
    long before = BoundedPdf.nameMemory().cleanups();
    List<Future<Long>> waiting = new ArrayList<>();
    try (PdfUse use = gate.enter();
        CheckedPdf open = admit(use, MANY_NAMES)) {
      for (int i = 0; i < 2; i++) {
        waiting.add(
            CompletableFuture.supplyAsync(
                () -> {
                  try (PdfUse next = gate.enter();
                      CheckedPdf pdf = admit(next, FEW_NAMES)) {
                    assertNames(pdf, "few", 5);
                    return BoundedPdf.nameMemory().cleanups();
                  } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                  }
                },
                threads));
      }
      Thread.sleep(500);
      assertThat(waiting).noneMatch(Future::isDone);
      assertThat(BoundedPdf.nameMemory().openDocuments()).isEqualTo(1);
      assertThat(open.pages()).hasSize(1);
    }
    for (Future<Long> next : waiting) {
      assertThat(next.get(5, TimeUnit.SECONDS)).isGreaterThan(before);
    }
  }

  @Test
  void theWaitEndsAtFiveSecondsWithoutOpeningNorCleaning() throws IOException {
    PdfGate gate = gate(Duration.ofSeconds(5));
    try (PdfUse slow = gate.enter();
        CheckedPdf open = admit(slow, MANY_NAMES);
        PdfUse next = gate.enter()) {
      long before = BoundedPdf.nameMemory().cleanups();
      long start = System.nanoTime();
      assertThatThrownBy(() -> admit(next, FEW_NAMES))
          .isInstanceOfSatisfying(
              PdfBusyException.class,
              e -> assertThat(e.reason()).isEqualTo(PdfBusyException.Reason.CLEANUP));
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .isBetween(Duration.ofMillis(4900), Duration.ofSeconds(8));
      assertThat(BoundedPdf.nameMemory().cleanups()).isEqualTo(before);
      assertNames(open, "many", 20_000);
    }
    assertThat(registry.get(PdfGateMetrics.REFUSALS).tag("reason", "cleanup").counter().count())
        .isEqualTo(1);
  }

  /** Volume fixo: documentos sempre sobrepostos, cada um com os nomes conferidos no fim. */
  @Test
  void overlappingDocumentsNeverSeeACleanupAndNeverHoldItBack() throws Exception {
    PdfGate gate = gate(Duration.ofSeconds(5));
    long before = BoundedPdf.nameMemory().cleanups();
    List<Future<?>> workers = new ArrayList<>();
    for (int thread = 0; thread < 4; thread++) {
      int own = thread;
      workers.add(
          threads.submit(() -> {
            for (int i = 0; i < 500; i++) {
              String prefix = "t" + own + "d" + i + "n";
              byte[] content = HostilePdfs.ownNames(prefix, 200);
              try (PdfUse use = gate.enter();
                  CheckedPdf pdf = admit(use, content)) {
                Thread.yield();
                assertNames(pdf, prefix, 200);
              }
            }
            return null;
          }));
    }
    for (Future<?> worker : workers) {
      worker.get(100, TimeUnit.SECONDS);
    }
    assertThat(BoundedPdf.nameMemory().cleanups()).isGreaterThan(before + 10);
    assertThat(BoundedPdf.nameMemory().retainedBytes()).isZero();
  }
}
