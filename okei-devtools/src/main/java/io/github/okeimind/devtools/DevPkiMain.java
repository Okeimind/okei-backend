package io.github.okeimind.devtools;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.jspecify.annotations.Nullable;

/**
 * Ponto de entrada do jar do {@code okei-devtools}.
 *
 * <pre>
 * java -jar okei-devtools.jar generate [--dir DIR] [--crl-port PORTA] [--force]
 * java -jar okei-devtools.jar serve [--dir DIR] [--tsa-port PORTA]
 * </pre>
 *
 * <p>{@code generate} grava a AC de teste em {@code DIR}; sem {@code --force}, não faz nada se o
 * material já existir. {@code serve} lê o material e sobe a LCR na porta gravada nos certificados e
 * a TSA na porta pedida, as duas só em loopback, até o processo receber um sinal de término.
 */
public final class DevPkiMain {

  public static final Path DEFAULT_DIR = Path.of(".okei-local", "pki");
  public static final int DEFAULT_TSA_PORT = 18318;
  public static final int DEFAULT_CRL_PORT = 18319;

  private static final String USAGE =
      """
      uso:
        java -jar okei-devtools.jar generate [--dir DIR] [--crl-port PORTA] [--force]
        java -jar okei-devtools.jar serve [--dir DIR] [--tsa-port PORTA]
      padrões: --dir %s, --crl-port %d, --tsa-port %d
      """
          .formatted(DEFAULT_DIR, DEFAULT_CRL_PORT, DEFAULT_TSA_PORT);

  private DevPkiMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && "serve".equals(args[0])) {
      Options options = Options.parse(args);
      if (options == null) {
        System.err.print(USAGE);
        System.exit(2);
        return;
      }
      CountDownLatch stopped = new CountDownLatch(1);
      RunningServers servers;
      try {
        servers = serve(options.dir(), options.tsaPort(), Clock.systemUTC());
      } catch (IOException e) {
        System.err.println(
            "falha ao subir a TSA e a LCR com o material de "
                + options.dir()
                + ": "
                + e.getMessage()
                + ". Gere o material com scripts/dev-pki.sh.");
        System.exit(1);
        return;
      }
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(() -> {
                servers.close();
                stopped.countDown();
              }));
      System.out.println("TSA em " + servers.tsaUri());
      System.out.println("LCR em " + servers.crlBaseUri() + "/crl/");
      stopped.await();
      return;
    }
    System.exit(run(args, System.out, System.err));
  }

  /** Executa {@code generate}. Devolve o código de saída. */
  static int run(String[] args, PrintStream out, PrintStream err) {
    Options options = Options.parse(args);
    if (options == null || !"generate".equals(options.command())) {
      err.print(USAGE);
      return 2;
    }
    try {
      return generate(options.dir(), options.crlPort(), options.force(), Clock.systemUTC(), out);
    } catch (IOException | RuntimeException e) {
      err.println("falha ao gerar o material em " + options.dir() + ": " + e.getMessage());
      return 1;
    }
  }

  static int generate(Path dir, int crlPort, boolean force, Clock clock, PrintStream out)
      throws IOException {
    if (PkiStore.exists(dir) && !force) {
      out.println("Material já existe em " + dir + "; nada a fazer. Use --force para gerar outro.");
      return 0;
    }
    URI crlBaseUri = URI.create("http://localhost:" + crlPort);
    TestPki pki = TestPkiGenerator.generate(new PkiOptions(clock, crlBaseUri));
    PkiStore.write(pki, new CrlPublisher(pki, clock), dir);
    out.println("AC de teste gerada em " + dir + " (LCR em " + crlBaseUri + "/crl/).");
    return 0;
  }

  /** Sobe a LCR e a TSA a partir do material gravado em {@code dir}. */
  public static RunningServers serve(Path dir, int tsaPort, Clock clock) throws IOException {
    TestPki pki = PkiStore.read(dir);
    int crlPort = pki.crlBaseUri().getPort();
    if (crlPort <= 0) {
      throw new IOException("CRL base URL without port: " + pki.crlBaseUri());
    }
    DevPkiHttpServer crlServer =
        DevPkiHttpServer.bind(crlPort).startCrls(new CrlPublisher(pki, clock));
    try {
      DevPkiHttpServer tsaServer =
          DevPkiHttpServer.startTsa(tsaPort, new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock));
      return new RunningServers(tsaServer, crlServer);
    } catch (IOException | RuntimeException e) {
      crlServer.close();
      throw e;
    }
  }

  /** Servidores da TSA e da LCR em execução. */
  public record RunningServers(DevPkiHttpServer tsa, DevPkiHttpServer crl)
      implements AutoCloseable {

    public URI tsaUri() {
      return tsa.tsaUri();
    }

    public URI crlBaseUri() {
      return crl.baseUri();
    }

    @Override
    public void close() {
      tsa.close();
      crl.close();
    }
  }

  record Options(String command, Path dir, int crlPort, int tsaPort, boolean force) {

    static @Nullable Options parse(String[] args) {
      if (args.length == 0 || !List.of("generate", "serve").contains(args[0])) {
        return null;
      }
      String command = args[0];
      Path dir = DEFAULT_DIR;
      int crlPort = DEFAULT_CRL_PORT;
      int tsaPort = DEFAULT_TSA_PORT;
      boolean force = false;
      for (int i = 1; i < args.length; i++) {
        String arg = args[i];
        boolean hasValue = i + 1 < args.length;
        switch (arg) {
          case "--dir" -> {
            if (!hasValue) {
              return null;
            }
            dir = Path.of(args[++i]);
          }
          case "--crl-port" -> {
            if (!hasValue || !"generate".equals(command)) {
              return null;
            }
            crlPort = port(args[++i]);
          }
          case "--tsa-port" -> {
            if (!hasValue || !"serve".equals(command)) {
              return null;
            }
            tsaPort = port(args[++i]);
          }
          case "--force" -> {
            if (!"generate".equals(command)) {
              return null;
            }
            force = true;
          }
          default -> {
            return null;
          }
        }
        if (crlPort < 0 || tsaPort < 0) {
          return null;
        }
      }
      return new Options(command, dir, crlPort, tsaPort, force);
    }

    private static int port(String value) {
      try {
        int port = Integer.parseInt(value);
        return port >= 1 && port <= 65535 ? port : -1;
      } catch (NumberFormatException e) {
        return -1;
      }
    }
  }
}
