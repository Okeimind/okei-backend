package io.github.okeimind;

import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Roda um comando com teto de tempo de relógio. No teto, encerra o comando e os filhos dele e
 * reprova o teste. Precisa do perl no PATH, como os hooks.
 */
public final class CappedCommand {

  public record Result(int exitCode, String output) {}

  /** Tempo de relógio em que um comando parado é encerrado, com os filhos, e reprova o teste. */
  static final Duration CEILING = Duration.ofSeconds(60);

  /** Espera pelo fim dos processos já encerrados. */
  private static final Duration CLEANUP = Duration.ofSeconds(10);

  /**
   * Com zero, o perl do líder não avisa que falta o locale do ambiente; o aviso entraria na saída
   * do comando.
   */
  private static final String LOCALE_WARNING = "PERL_BADLANG";

  /**
   * Roda o comando num grupo de processos próprio e lidera esse grupo. Um filho deixado por um hook
   * que já terminou perde o pai, mas continua no grupo.
   *
   * <p>O líder fecha a saída quando o comando termina e só sai quando o teste fecha a entrada dele.
   * Enquanto ele vive, o sistema não dá o número do grupo a outro processo.
   *
   * <p>O primeiro argumento é a marca que vai para a saída quando o comando não chega a começar. O
   * segundo é o valor de {@link #LOCALE_WARNING} que o comando recebe, depois de um sinal de igual,
   * ou vazio quando a variável não existe.
   */
  private static final String LEADER =
      """
      my $notStarted = shift;
      my $localeWarning = shift;
      delete $ENV{PERL_BADLANG};
      $ENV{PERL_BADLANG} = substr($localeWarning, 1) if $localeWarning ne '';
      setpgrp(0, 0);
      my $pid = fork() // die "fork: $!\\n";
      if ($pid == 0) { exec { $ARGV[0] } @ARGV or die "$notStarted$!\\n" }
      waitpid($pid, 0);
      my $code = $? & 127 ? 128 + ($? & 127) : $? >> 8;
      close(STDOUT);
      close(STDERR);
      sysread(STDIN, my $end, 1);
      exit($code);
      """;

  private CappedCommand() {}

  /**
   * Roda o comando com o teto padrão, com o erro junto da saída.
   *
   * @throws IOException se o comando não chega a começar, como no {@link ProcessBuilder#start()}
   */
  public static Result run(ProcessBuilder builder) throws Exception {
    return run(builder, CEILING);
  }

  public static Result run(ProcessBuilder builder, Duration ceiling) throws Exception {
    List<String> original = builder.command();
    List<String> command = List.copyOf(original);
    String notStarted = UUID.randomUUID() + " ";
    Map<String, String> environment = builder.environment();
    String localeWarning = environment.get(LOCALE_WARNING);
    List<String> led =
        new ArrayList<>(
            List.of(
                "perl",
                "-e",
                LEADER,
                "--",
                notStarted,
                localeWarning == null ? "" : "=" + localeWarning));
    led.addAll(command);
    environment.put(LOCALE_WARNING, "0");
    builder.command(led).redirectErrorStream(true);

    Process leader;
    try {
      leader = builder.start();
    } finally {
      // Sem isso, quem rodasse o mesmo builder de novo poria um líder dentro do outro
      builder.command(original);
      if (localeWarning == null) {
        environment.remove(LOCALE_WARNING);
      } else {
        environment.put(LOCALE_WARNING, localeWarning);
      }
    }
    // A leitura só termina quando o último processo com a saída aberta sai, então fica em outra
    // thread, e o teto conta desde o início
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    Thread reader = Thread.ofVirtual().start(() -> copy(leader, output));
    if (!reader.join(ceiling)) {
      killGroup(leader);
      reader.join(CLEANUP);
      fail(
          "O teto de %d s encerrou o comando e os filhos dele: %s%nSaída até o teto:%n%s"
              .formatted(ceiling.toSeconds(), command, output.toString(StandardCharsets.UTF_8)));
    }
    leader.getOutputStream().close();
    if (!leader.waitFor(CLEANUP.toSeconds(), TimeUnit.SECONDS)) {
      killGroup(leader);
      fail("O comando fechou a saída e não terminou: " + command);
    }
    Result result = new Result(leader.exitValue(), output.toString(StandardCharsets.UTF_8));
    // Pode haver aviso antes da marca, mas ela abre uma linha. No meio de uma, são os argumentos do
    // líder, que o ps mostra
    int failure = ("\n" + result.output()).indexOf("\n" + notStarted);
    if (failure >= 0) {
      throw new IOException(
          "O comando não começou: %s: %s"
              .formatted(
                  command, result.output().substring(failure + notStarted.length()).strip()));
    }
    return result;
  }

  private static void copy(Process process, ByteArrayOutputStream output) {
    try (InputStream input = process.getInputStream()) {
      input.transferTo(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Encerra o grupo pelo número do líder, que ainda está vivo e foi iniciado por este teste. */
  private static void killGroup(Process leader) throws Exception {
    if (leader.isAlive()) {
      new ProcessBuilder("bash", "-c", "kill -KILL -- \"-$1\"", "teto", Long.toString(leader.pid()))
          .redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .start()
          .waitFor(CLEANUP.toSeconds(), TimeUnit.SECONDS);
    }
    // Se o líder ainda nem criou o grupo, o kill acima não acha ninguém
    leader.destroyForcibly();
  }
}
