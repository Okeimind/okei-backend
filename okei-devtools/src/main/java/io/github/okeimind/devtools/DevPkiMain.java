package io.github.okeimind.devtools;

import java.io.IOException;
import java.io.PrintStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Ponto de entrada do jar do {@code okei-devtools}.
 *
 * <pre>
 * java -jar okei-devtools.jar generate [--dir DIR] [--crl-host HOST] [--crl-port PORTA] [--force]
 * java -jar okei-devtools.jar serve [--dir DIR] [--bind IP] [--tsa-port PORTA]
 * </pre>
 *
 * <p>{@code generate} grava a AC de teste em {@code DIR}, com a LCR em {@code http://HOST:PORTA};
 * sem {@code --force}, não faz nada se o material já existir. {@code serve} lê o material e sobe a
 * LCR na porta gravada nos certificados e a TSA na porta pedida, as duas no endereço de {@code
 * --bind} (padrão {@code 127.0.0.1}), até o processo receber um sinal de término.
 */
public final class DevPkiMain {

  public static final Path DEFAULT_DIR = Path.of(".okei-local", "pki");
  public static final int DEFAULT_TSA_PORT = 18318;
  public static final int DEFAULT_CRL_PORT = 18319;
  public static final String DEFAULT_BIND = "127.0.0.1";
  public static final String DEFAULT_CRL_HOST = "localhost";

  private static final String USAGE =
      """
      uso:
        java -jar okei-devtools.jar generate [--dir DIR] [--crl-host HOST] [--crl-port PORTA] [--force]
        java -jar okei-devtools.jar serve [--dir DIR] [--bind IP] [--tsa-port PORTA]
      padrões: --dir %s, --crl-host %s, --crl-port %d, --bind %s, --tsa-port %d
      --crl-host aceita nome de host ou IP, sem esquema, porta nem caminho
      --bind aceita só endereço IP literal
      """
          .formatted(
              DEFAULT_DIR, DEFAULT_CRL_HOST, DEFAULT_CRL_PORT, DEFAULT_BIND, DEFAULT_TSA_PORT);

  private static final Pattern IPV4 =
      Pattern.compile(
          "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
  private static final Pattern HOST_NAME =
      Pattern.compile(
          "[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*");
  private static final Pattern DIGITS = Pattern.compile("\\d+");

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
        servers = serve(options.dir(), options.bind(), options.tsaPort(), Clock.systemUTC());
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
      System.out.println(
          "TSA escutando em "
              + hostAndPort(options.bind(), servers.tsa().port())
              + ", caminho /tsa");
      System.out.println(
          "LCR escutando em "
              + hostAndPort(options.bind(), servers.crl().port())
              + ", caminho /crl/ (URL nos certificados: "
              + servers.certificateCrlBaseUri()
              + "/crl/)");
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
      return generate(
          options.dir(),
          options.crlHost(),
          options.crlPort(),
          options.force(),
          Clock.systemUTC(),
          out);
    } catch (IOException | RuntimeException e) {
      err.println("falha ao gerar o material em " + options.dir() + ": " + e.getMessage());
      return 1;
    }
  }

  /** Gera o material com a LCR em {@code localhost}. */
  static int generate(Path dir, int crlPort, boolean force, Clock clock, PrintStream out)
      throws IOException {
    return generate(dir, DEFAULT_CRL_HOST, crlPort, force, clock, out);
  }

  static int generate(
      Path dir, String crlHost, int crlPort, boolean force, Clock clock, PrintStream out)
      throws IOException {
    URI crlBaseUri = crlBaseUri(crlHost, crlPort);
    if (PkiStore.exists(dir) && !force) {
      URI current = PkiStore.crlBaseUri(dir);
      if (current.equals(crlBaseUri)) {
        out.println(
            "Material já existe em " + dir + "; nada a fazer. Use --force para gerar outro.");
      } else {
        out.println(
            "Material já existe em "
                + dir
                + " com a LCR em "
                + current
                + ", diferente do pedido ("
                + crlBaseUri
                + "); nada a fazer. Use --force para gerar outro com o endereço novo.");
      }
      return 0;
    }
    TestPki pki = TestPkiGenerator.generate(new PkiOptions(clock, crlBaseUri));
    PkiStore.write(pki, new CrlPublisher(pki, clock), dir);
    out.println("AC de teste gerada em " + dir + " (LCR em " + crlBaseUri + "/crl/).");
    return 0;
  }

  /** Endereço base da LCR, {@code http://HOST:PORTA}, com IPv6 entre colchetes. */
  static URI crlBaseUri(String crlHost, int crlPort) {
    String host = crlHost.contains(":") ? "[" + crlHost + "]" : crlHost;
    return URI.create("http://" + host + ":" + crlPort);
  }

  /** Sobe a LCR e a TSA no loopback, a partir do material gravado em {@code dir}. */
  public static RunningServers serve(Path dir, int tsaPort, Clock clock) throws IOException {
    return serve(dir, InetAddress.getLoopbackAddress(), tsaPort, clock);
  }

  /** Sobe a LCR e a TSA no endereço dado, a partir do material gravado em {@code dir}. */
  public static RunningServers serve(Path dir, InetAddress bind, int tsaPort, Clock clock)
      throws IOException {
    TestPki pki = PkiStore.read(dir);
    int crlPort = pki.crlBaseUri().getPort();
    if (crlPort <= 0) {
      throw new IOException("CRL base URL without port: " + pki.crlBaseUri());
    }
    DevPkiHttpServer crlServer =
        DevPkiHttpServer.bind(bind, crlPort).startCrls(new CrlPublisher(pki, clock));
    try {
      DevPkiHttpServer tsaServer =
          DevPkiHttpServer.startTsa(
              bind, tsaPort, new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock));
      return new RunningServers(tsaServer, crlServer, pki.crlBaseUri());
    } catch (IOException | RuntimeException e) {
      crlServer.close();
      throw e;
    }
  }

  /** Endereço pedido em {@code --bind} e a porta, com IPv6 entre colchetes. */
  private static String hostAndPort(InetAddress bind, int port) {
    String host = bind.getHostAddress();
    if (bind instanceof Inet6Address) {
      host = "[" + host + "]";
    }
    return host + ":" + port;
  }

  /** Endereço IP literal, sem consulta de nome. Devolve {@code null} se o valor não for um IP. */
  static @Nullable InetAddress parseBind(String value) {
    if (IPV4.matcher(value).matches()) {
      return InetAddress.ofLiteral(value);
    }
    if (value.contains(":") && !value.contains("%") && !value.contains("[")) {
      try {
        return Inet6Address.ofLiteral(value);
      } catch (IllegalArgumentException e) {
        return null;
      }
    }
    return null;
  }

  /** Nome de host ou IP, sem esquema, porta nem caminho. */
  static boolean isValidCrlHost(String value) {
    if (parseBind(value) != null) {
      return true;
    }
    if (value.length() > 253 || !HOST_NAME.matcher(value).matches()) {
      return false;
    }
    // Nome cujo último rótulo só tem dígitos só vale como IPv4, já conferido acima.
    String lastLabel = value.substring(value.lastIndexOf('.') + 1);
    return !DIGITS.matcher(lastLabel).matches();
  }

  /** Servidores da TSA e da LCR em execução. */
  public record RunningServers(
      DevPkiHttpServer tsa, DevPkiHttpServer crl, URI certificateCrlBaseUri)
      implements AutoCloseable {

    public URI tsaUri() {
      return tsa.tsaUri();
    }

    /** Endereço base da LCR em {@code localhost}, na porta em que o servidor escuta. */
    public URI crlBaseUri() {
      return crl.baseUri();
    }

    @Override
    public void close() {
      tsa.close();
      crl.close();
    }
  }

  record Options(
      String command,
      Path dir,
      String crlHost,
      int crlPort,
      InetAddress bind,
      int tsaPort,
      boolean force) {

    static @Nullable Options parse(String[] args) {
      if (args.length == 0 || !List.of("generate", "serve").contains(args[0])) {
        return null;
      }
      String command = args[0];
      boolean generate = "generate".equals(command);
      Path dir = DEFAULT_DIR;
      String crlHost = DEFAULT_CRL_HOST;
      int crlPort = DEFAULT_CRL_PORT;
      InetAddress bind = InetAddress.ofLiteral(DEFAULT_BIND);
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
          case "--crl-host" -> {
            if (!hasValue || !generate || !isValidCrlHost(args[i + 1])) {
              return null;
            }
            crlHost = args[++i];
          }
          case "--crl-port" -> {
            if (!hasValue || !generate) {
              return null;
            }
            crlPort = port(args[++i]);
          }
          case "--bind" -> {
            InetAddress address = hasValue && !generate ? parseBind(args[i + 1]) : null;
            if (address == null) {
              return null;
            }
            bind = address;
            i++;
          }
          case "--tsa-port" -> {
            if (!hasValue || generate) {
              return null;
            }
            tsaPort = port(args[++i]);
          }
          case "--force" -> {
            if (!generate) {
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
      return new Options(command, dir, crlHost, crlPort, bind, tsaPort, force);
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
