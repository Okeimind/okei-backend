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

  private ParsedNames names(Duration wait) {
    return new ParsedNames(1000, wait, cleanups::incrementAndGet);
  }

  @Test
  void theLastDocumentToCloseCleans() {
    ParsedNames names = names(LONG);
    names.open();
    names.open();
    names.read(1, 10);

    names.close();
    assertThat(cleanups).hasValue(0);
    assertThat(names.retainedBytes()).isPositive();

    names.close();
    assertThat(cleanups).hasValue(1);
    assertThat(names.retainedBytes()).isZero();
  }

  /** Dois documentos sempre sobrepostos: sem a espera, a contagem nunca chegaria a zero. */
  @Test
  void aPendingCleanupHoldsNewDocumentsUntilTheOpenOnesClose() throws Exception {
    ParsedNames names = names(LONG);
    names.open();
    names.open();
    names.read(1, 5000);

    CompletableFuture<Void> next = CompletableFuture.runAsync(names::open, threads);
    names.close();
    Thread.sleep(200);
    assertThat(next).isNotDone();

    names.close();
    next.get(5, TimeUnit.SECONDS);
    assertThat(cleanups).hasValue(1);
  }

  @Test
  void belowTheThresholdNobodyWaits() throws Exception {
    ParsedNames names = names(LONG);
    names.open();
    names.read(1, 10);

    CompletableFuture.runAsync(names::open, threads).get(5, TimeUnit.SECONDS);
    assertThat(cleanups).hasValue(0);
  }

  /** Um documento lento: quem espera desiste no prazo, sem abrir e sem limpar por baixo dele. */
  @Test
  void theWaitEndsWithABusyRefusalAndNeverOpensWithoutCleaning() {
    ParsedNames names = names(Duration.ofMillis(300));
    names.open();
    names.read(1, 5000);

    for (int i = 0; i < 2; i++) {
      long start = System.nanoTime();
      assertThatThrownBy(names::open).isInstanceOf(PdfBusyException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .isBetween(Duration.ofMillis(290), Duration.ofSeconds(5));
    }
    assertThat(cleanups).hasValue(0);

    names.close();
    assertThat(cleanups).hasValue(1);
    names.open();
    names.close();
  }

  /** Um documento aberto de dentro de outro, em outra thread, com a limpeza pendente: não trava. */
  @Test
  void aDocumentOpenedInsideAnotherDoesNotBlockForever() throws Exception {
    ParsedNames names = names(Duration.ofMillis(300));
    names.open();
    names.read(1, 5000);

    CompletableFuture<Void> inner = CompletableFuture.runAsync(names::open, threads);
    assertThatThrownBy(() -> inner.get(5, TimeUnit.SECONDS))
        .hasCauseInstanceOf(PdfBusyException.class);
    names.close();

    assertThat(cleanups).hasValue(1);
  }

  @Test
  void anInterruptedWaitRefusesAndHoldsNoSlot() throws Exception {
    ParsedNames names = names(LONG);
    names.open();
    names.read(1, 5000);

    Thread.currentThread().interrupt();
    assertThatThrownBy(names::open)
        .isInstanceOfSatisfying(
            PdfRefusedException.class,
            e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.INTERRUPTED));
    assertThat(Thread.interrupted()).isTrue();

    names.close();
    assertThat(cleanups).hasValue(1);
  }
}
