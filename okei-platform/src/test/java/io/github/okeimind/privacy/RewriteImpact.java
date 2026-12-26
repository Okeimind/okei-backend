package io.github.okeimind.privacy;

import io.github.okeimind.privacy.KeyRequest.LockTimeouts;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * O que uma rodada da reescrita custou a quem lê chaves, contra os três limites do que o cliente
 * percebe: a janela de recusa de cada partição, os 503 seguidos de um signatário e a parte das
 * leituras do dia.
 *
 * <p>A janela observada vai da primeira à última leitura recusada, e com poucas leituras por
 * partição ela sai menor que a real. O teto dela é a duração da reescrita menos o {@code
 * lock_timeout}: a leitura que chega depois disso ainda alcança a partição solta. Quando o
 * observado cabe no limite e o teto não, a medida não decide.
 *
 * <p>A leitura que ficou sem conexão também é 503 para o cliente, mas a fila do pool pega todas as
 * partições e dura mais que a trava: esse tempo não entra em janela nenhuma. Com uma só delas na
 * rodada, a janela não sai como a que cabe.
 *
 * @param withoutConnection as leituras da rodada que não conseguiram uma conexão do pool
 */
record RewriteImpact(List<Window> windows, List<SignerWait> signers, long withoutConnection) {

  /** Um {@code Retry-After} de 1 s mais o {@code lock_timeout} de 1 s. */
  static final double LARGEST_WINDOW_SECONDS = 2;

  static final double LARGEST_DAILY_PERCENT = 0.1;

  /** Em ordem de gravidade. */
  enum Verdict {
    WITHIN("cabe"),
    UNDECIDED("a medida não decide"),
    PERCEPTIBLE("perceptível");

    private final String text;

    Verdict(String text) {
      this.text = text;
    }

    @Override
    public String toString() {
      return text;
    }
  }

  /** A janela de recusa de uma partição, em segundos: a observada e o teto. */
  record Window(int partition, double observed, double ceiling) {}

  /** Um signatário que repete depois do {@code Retry-After}, com as recusas que recebeu em fila. */
  record SignerWait(int partition, long arrived, List<String> refusals) {}

  /**
   * @param reads as leituras da rodada, com as repetidas
   * @param rewriteSeconds a duração da reescrita de cada partição; a que faltar fica sem teto
   */
  static RewriteImpact of(
      Collection<KeyRequest> reads,
      Collection<SignerWait> signers,
      Map<Integer, Double> rewriteSeconds,
      Duration lockTimeout) {
    Map<Integer, Double> observed =
        KeyRequest.lockTimeouts(reads).stream()
            .collect(Collectors.toMap(LockTimeouts::partition, LockTimeouts::seconds));
    List<Window> windows =
        IntStream.range(0, KeyRequest.PARTITIONS)
            .mapToObj(partition -> {
              double held = rewriteSeconds.getOrDefault(partition, Double.POSITIVE_INFINITY);
              double seen = observed.getOrDefault(partition, 0.0);
              double ceiling = Math.max(0, held - lockTimeout.toNanos() / 1e9);
              return new Window(partition, seen, Math.max(seen, ceiling));
            })
            .toList();
    long withoutConnection =
        reads.stream().filter(read -> KeyRequest.NO_CONNECTION.equals(read.failure())).count();
    return new RewriteImpact(windows, List.copyOf(signers), withoutConnection);
  }

  Verdict window() {
    Verdict byLock =
        verdict(
            Collections.max(windows.stream().map(Window::observed).toList()),
            largestCeiling(),
            LARGEST_WINDOW_SECONDS);
    return byLock == Verdict.WITHIN && withoutConnection > 0 ? Verdict.UNDECIDED : byLock;
  }

  /** Dois 503 seguidos pedem uma janela maior que o prazo da trava mais o {@code Retry-After}. */
  Verdict signer() {
    if (refusedTwice() > 0) {
      return Verdict.PERCEPTIBLE;
    }
    return largestCeiling() > LARGEST_WINDOW_SECONDS ? Verdict.UNDECIDED : Verdict.WITHIN;
  }

  Verdict daily(Duration betweenRounds) {
    return verdict(
        dailyPercent(betweenRounds), dailyPercentCeiling(betweenRounds), LARGEST_DAILY_PERCENT);
  }

  Verdict overall(Duration betweenRounds) {
    return Collections.max(List.of(window(), signer(), daily(betweenRounds)));
  }

  long refusedTwice() {
    return signers.stream().filter(signer -> signer.refusals().size() > 1).count();
  }

  int longestRefusal() {
    return signers.stream().mapToInt(signer -> signer.refusals().size()).max().orElse(0);
  }

  /**
   * A soma das janelas no dia sobre os segundos do dia, com as leituras espalhadas por igual no
   * tempo. Conta como se toda leitura fosse à partição em reescrita, o que erra para o lado seguro:
   * com as chaves espalhadas por igual, só uma em cada dezesseis vai.
   */
  double dailyPercent(Duration betweenRounds) {
    return percentOfTheDay(windows.stream().mapToDouble(Window::observed).sum(), betweenRounds);
  }

  double dailyPercentCeiling(Duration betweenRounds) {
    return percentOfTheDay(windows.stream().mapToDouble(Window::ceiling).sum(), betweenRounds);
  }

  /**
   * Quantas vezes por dia todas as partições podem ser refeitas, além da rodada, antes de a parte
   * do dia passar do limite, pelo teto das janelas. Vazio quando não há janela nenhuma.
   */
  OptionalLong extraRewritesInADay(Duration betweenRounds) {
    double seconds = windows.stream().mapToDouble(Window::ceiling).sum();
    if (seconds == 0) {
      return OptionalLong.empty();
    }
    double day = Duration.ofDays(1).toSeconds();
    double allowed = LARGEST_DAILY_PERCENT / 100 * day / seconds - day / betweenRounds.toSeconds();
    return OptionalLong.of(Math.max(0, (long) allowed));
  }

  /** As linhas do relatório de uma rodada. */
  List<String> lines(Duration betweenRounds) {
    List<String> lines = new ArrayList<>();
    for (Window window : windows) {
      lines.add(
          String.format(
              Locale.ROOT,
              "  partição %02d: recusa por %.2f s, teto %.2f s",
              window.partition(),
              window.observed(),
              window.ceiling()));
    }
    lines.add(
        String.format(
            Locale.ROOT,
            "  1. janela de uma partição até %.0f s, com %d leituras sem conexão fora dela: %s",
            LARGEST_WINDOW_SECONDS,
            withoutConnection,
            window()));
    lines.add(
        String.format(
            Locale.ROOT,
            "  2. signatário com dois 503 seguidos: %d de %d, no máximo %d em fila: %s",
            refusedTwice(),
            signers.size(),
            longestRefusal(),
            signer()));
    lines.add(
        String.format(
            Locale.ROOT,
            "  3. leituras do dia com 55P03 até %.1f%%: %.4f%%, teto %.4f%%, rodada a cada %d h: %s",
            LARGEST_DAILY_PERCENT,
            dailyPercent(betweenRounds),
            dailyPercentCeiling(betweenRounds),
            betweenRounds.toHours(),
            daily(betweenRounds)));
    lines.add(
        String.format(
            Locale.ROOT,
            "     com uma leitura em cada dezesseis na partição: %.4f%%, teto %.4f%%",
            dailyPercent(betweenRounds) / KeyRequest.PARTITIONS,
            dailyPercentCeiling(betweenRounds) / KeyRequest.PARTITIONS));
    OptionalLong extra = extraRewritesInADay(betweenRounds);
    lines.add(
        "     rodadas a mais que ainda cabem no dia: "
            + (extra.isPresent() ? extra.getAsLong() : "sem janela, sem limite"));
    lines.add("  para o cliente: " + overall(betweenRounds));
    return lines;
  }

  private double largestCeiling() {
    return Collections.max(windows.stream().map(Window::ceiling).toList());
  }

  /** Uma rodada a cada {@code betweenRounds}: a soma por dia e a divisão pelo dia se cancelam. */
  private static double percentOfTheDay(double seconds, Duration betweenRounds) {
    return 100 * seconds / betweenRounds.toSeconds();
  }

  private static Verdict verdict(double observed, double ceiling, double limit) {
    if (observed > limit) {
      return Verdict.PERCEPTIBLE;
    }
    return ceiling > limit ? Verdict.UNDECIDED : Verdict.WITHIN;
  }
}
