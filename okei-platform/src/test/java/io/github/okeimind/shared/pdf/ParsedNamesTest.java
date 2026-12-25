package io.github.okeimind.shared.pdf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Quando a memória dos nomes é limpa, quem espera por ela e até quando. */
@Timeout(30)
class ParsedNamesTest {

  private static final Duration LONG = Duration.ofSeconds(20);

  private final AtomicInteger cleanups = new AtomicInteger();
  private final ExecutorService threads = Executors.newCachedThreadPool();

  @AfterEach
  void stop() {
    threads.shutdownNow();
  }

  private final ParsedNames names = new ParsedNames(cleanups::incrementAndGet);

  private void open(Duration longestWait) {
    names.open(new NameCleanup(1000, longestWait));
  }

  @Test
  void theLastDocumentToCloseCleans() {
    Duration wait = LONG;
    open(wait);
    open(wait);
    names.read(1, 10);

    names.close();
    assertThat(cleanups).hasValue(0);
    assertThat(names.memory().retainedBytes()).isPositive();

    names.close();
    assertThat(cleanups).hasValue(1);
    assertThat(names.memory().retainedBytes()).isZero();
  }

  /** Dois documentos sempre sobrepostos: sem a espera, a contagem nunca chegaria a zero. */
  @Test
  void aPendingCleanupHoldsNewDocumentsUntilTheOpenOnesClose() throws Exception {
    Duration wait = LONG;
    open(wait);
    open(wait);
    names.read(1, 5000);

    CompletableFuture<Void> next = CompletableFuture.runAsync(() -> open(wait), threads);
    names.close();
    Thread.sleep(200);
    assertThat(next).isNotDone();

    names.close();
    next.get(5, TimeUnit.SECONDS);
    assertThat(cleanups).hasValue(1);
  }

  @Test
  void belowTheThresholdNobodyWaits() throws Exception {
    Duration wait = LONG;
    open(wait);
    names.read(1, 10);

    CompletableFuture.runAsync(() -> open(wait), threads).get(5, TimeUnit.SECONDS);
    assertThat(cleanups).hasValue(0);
  }

  /** Um documento lento: quem espera desiste no prazo, sem abrir e sem limpar por baixo dele. */
  @Test
  void theWaitEndsWithABusyRefusalAndNeverOpensWithoutCleaning() {
    Duration wait = Duration.ofMillis(300);
    open(wait);
    names.read(1, 5000);

    for (int i = 0; i < 2; i++) {
      long start = System.nanoTime();
      assertThatThrownBy(() -> open(wait)).isInstanceOf(PdfBusyException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .isBetween(Duration.ofMillis(290), Duration.ofSeconds(5));
    }
    assertThat(cleanups).hasValue(0);
    assertThat(names.memory().waits()).isEqualTo(2);
    assertThat(names.memory().waited()).isGreaterThan(Duration.ofMillis(580));

    names.close();
    assertThat(cleanups).hasValue(1);
    open(wait);
    names.close();
  }

  /** A revisão do arquivo já aberto não espera por ele mesmo. */
  @Test
  void aDocumentOpenedInsideAnotherDoesNotWaitForIt() {
    assertThatThrownBy(names::openInside).isInstanceOf(IllegalStateException.class);
    open(LONG);
    names.read(1, 5000);

    names.openInside();
    names.close();
    assertThat(cleanups).hasValue(0);
    names.close();
    assertThat(cleanups).hasValue(1);
    assertThat(names.memory()).isEqualTo(new NameMemory(0, 0, 1, 0, Duration.ZERO));
  }

  /** Um documento aberto por engano de dentro de outro, em outra thread: espera só até o prazo. */
  @Test
  void aDocumentOpenedInsideAnotherDoesNotBlockForever() throws Exception {
    Duration wait = Duration.ofMillis(300);
    open(wait);
    names.read(1, 5000);

    CompletableFuture<Void> inner = CompletableFuture.runAsync(() -> open(wait), threads);
    assertThatThrownBy(() -> inner.get(5, TimeUnit.SECONDS))
        .hasCauseInstanceOf(PdfBusyException.class);
    names.close();

    assertThat(cleanups).hasValue(1);
  }

  @Test
  void anInterruptedWaitRefusesAndHoldsNoSlot() throws Exception {
    Duration wait = LONG;
    open(wait);
    names.read(1, 5000);

    Thread.currentThread().interrupt();
    assertThatThrownBy(() -> open(wait))
        .isInstanceOfSatisfying(
            PdfRefusedException.class,
            e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.INTERRUPTED));
    assertThat(Thread.interrupted()).isTrue();

    names.close();
    assertThat(cleanups).hasValue(1);
  }
}
