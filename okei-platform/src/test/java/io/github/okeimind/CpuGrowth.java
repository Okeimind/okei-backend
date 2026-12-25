package io.github.okeimind;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Quanto o tempo de CPU de um comando cresce quando a entrada fica {@link #SCALE} vezes maior.
 *
 * <p>Num custo linear, a CPU cresce no máximo {@link #SCALE} vezes; num quadrático, chega perto do
 * quadrado disso. {@link #linear()} aceita até {@link #LIMIT} vezes: o dobro do linear, de folga
 * para núcleos de velocidade diferente. A espera por CPU numa máquina ocupada não entra na conta,
 * então o resultado não depende da carga.
 *
 * <p>A CPU é a do comando e dos processos que ele esperou, medida pelo {@code times} do bash. De
 * cada tamanho vale a menor de até {@link #RUNS} medidas.
 *
 * <p>Um comando que sobe vários processos tem um custo fixo que esconde o crescimento. Para ele, a
 * medida desconta a CPU gasta com uma entrada mínima.
 *
 * @param fixed CPU com a entrada mínima, ou zero quando o custo fixo não é descontado
 * @param small menor CPU com a entrada pequena
 * @param large menor CPU com a entrada grande
 */
record CpuGrowth(Duration fixed, Duration small, Duration large) {

  /** Razão entre o tamanho das duas entradas. */
  static final int SCALE = 8;

  static final int LIMIT = 2 * SCALE;

  private static final int RUNS = 3;

  /**
   * Fração do custo fixo abaixo da qual a diferença para a entrada pequena é ruído da medida: o
   * custo fixo de um hook varia até um quinto de uma medida para outra.
   */
  private static final int NOISE = 4;

  /** CPU, em segundos, em que o sistema mata o processo da entrada pequena. */
  private static final long SMALL_BUDGET = 20;

  /**
   * CPU em que a entrada grande já não é linear, para uma expressão muito cara reprovar sem demora.
   * É um teto contra travamento: as medidas lineares ficam abaixo de poucos segundos.
   */
  private static final Duration CEILING = Duration.ofSeconds(30);

  /** Código de saída do processo morto pelo limite de CPU: 128 mais o SIGXCPU. */
  static final int OUT_OF_CPU = 152;

  private static final Pattern TIMES = Pattern.compile("(\\d+)m(\\d+[.,]\\d+)s");

  /** Roda o comando de um dos tamanhos, já embrulhado na medida. */
  interface Command {
    void run(List<String> wrapper) throws Exception;
  }

  /**
   * Mede as duas entradas.
   *
   * @param times arquivo onde o bash grava os tempos
   */
  static CpuGrowth measure(Path times, Command small, Command large) throws Exception {
    return measure(times, Duration.ZERO, small, large);
  }

  /** Mede as duas entradas e desconta de cada uma a CPU gasta com a entrada mínima. */
  static CpuGrowth measureAbove(Path times, Command minimal, Command small, Command large)
      throws Exception {
    return measure(times, leastCpu(times, minimal), small, large);
  }

  private static CpuGrowth measure(Path times, Duration fixed, Command small, Command large)
      throws Exception {
    Duration least = leastCpu(times, small);
    // O primeiro segundo inteiro acima do aceito: quem chega a ele já reprovou, e a medida não
    // se repete. O sistema mata o processo um segundo depois
    long excess = min(accepted(fixed, least).plusSeconds(1), CEILING).toSeconds();
    long budget = excess + 1;
    CpuGrowth growth = new CpuGrowth(fixed, least, cpu(times, large, budget));
    for (int run = 1; run < RUNS && !growth.linear(); run++) {
      if (growth.large().toSeconds() >= excess) {
        return growth;
      }
      growth = new CpuGrowth(fixed, least, min(growth.large(), cpu(times, large, budget)));
    }
    return growth;
  }

  boolean linear() {
    return large.compareTo(CEILING) < 0 && large.compareTo(accepted(fixed, small)) <= 0;
  }

  /** Maior CPU aceita na entrada grande. */
  private static Duration accepted(Duration fixed, Duration small) {
    Duration growing = max(small.minus(fixed), fixed.dividedBy(NOISE));
    return fixed.plus(growing.multipliedBy(LIMIT));
  }

  private static Duration leastCpu(Path times, Command command) throws Exception {
    Duration least = cpu(times, command, SMALL_BUDGET);
    for (int run = 1; run < RUNS; run++) {
      least = min(least, cpu(times, command, SMALL_BUDGET));
    }
    return least;
  }

  private static Duration min(Duration a, Duration b) {
    return a.compareTo(b) <= 0 ? a : b;
  }

  private static Duration max(Duration a, Duration b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  private static Duration cpu(Path times, Command command, long budget) throws Exception {
    command.run(
        List.of(
            "bash",
            "-c",
            "ulimit -St "
                + budget
                + "; out=\"$1\"; shift; \"$@\"; code=$?; times >\"$out\"; exit $code",
            "cpu",
            times.toString()));
    // A segunda linha do times é a dos processos filhos: usuário e sistema
    Matcher matcher = TIMES.matcher(Files.readAllLines(times).get(1));
    Duration total = Duration.ZERO;
    int fields = 0;
    while (matcher.find()) {
      BigDecimal seconds = new BigDecimal(matcher.group(2).replace(',', '.'));
      total =
          total
              .plusMinutes(Long.parseLong(matcher.group(1)))
              .plusMillis(seconds.movePointRight(3).longValue());
      fields++;
    }
    if (fields != 2 || total.isZero()) {
      throw new IOException("times sem a CPU dos processos filhos");
    }
    return total;
  }

  static List<String> join(List<String> wrapper, List<String> command) {
    List<String> all = new ArrayList<>(wrapper);
    all.addAll(command);
    return all;
  }

  /** Uma thread ocupada por processador, até o {@link #close()}. */
  static final class Load implements AutoCloseable {

    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running = true;

    Load() {
      for (int i = 0; i < Runtime.getRuntime().availableProcessors(); i++) {
        threads.add(
            Thread.ofPlatform()
                .daemon()
                .name("cpu-load-" + i)
                .start(() -> {
                  while (running) {
                    Thread.onSpinWait();
                  }
                }));
      }
    }

    @Override
    public void close() throws InterruptedException {
      running = false;
      for (Thread thread : threads) {
        thread.join(TimeUnit.SECONDS.toMillis(10));
      }
    }
  }
}
