package io.github.okeimind.shared.outbound;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.adapters.tsa.TestTls;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.LoggerFactory;

/**
 * Caminhos de falha do cliente de saída para a varredura de log, com canário no nome do host, no
 * caminho, na consulta, no {@code Location}, num cabeçalho e no corpo da resposta, e num cabeçalho
 * e no corpo do pedido. O logger raiz fica em {@code DEBUG} durante a varredura; o do HttpClient
 * segue a configuração da aplicação, a não ser no controle.
 */
public final class OutboundLogScan {

  private static final String HTTP_CLIENT_LOGGER = "org.apache.hc";
  private static final InetAddress STAND_IN = TestOutbound.address("127.0.0.1");
  private static final InetAddress INTERNAL = TestOutbound.address("169.254.169.254");

  public final List<String> lines = new ArrayList<>();
  public final List<String> exceptionTexts = new ArrayList<>();
  public final List<String> outcomes = new ArrayList<>();
  public final List<String> metricTags = new ArrayList<>();
  public final Map<String, String> canaries = new LinkedHashMap<>();

  /** Endereços que nenhuma linha pode trazer. */
  public final List<String> addresses =
      List.of(STAND_IN.getHostAddress(), INTERNAL.getHostAddress());

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private OutboundLogScan() {
    for (String name :
        List.of(
            "host",
            "path",
            "query",
            "location",
            "response header",
            "body",
            "request header",
            "request body",
            "lookup")) {
      canaries.put(name, "canary" + letters());
    }
  }

  /** Só letras, para a máscara de dado pessoal não confundir o canário com número. */
  private static String letters() {
    SecureRandom random = new SecureRandom();
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < 20; i++) {
      text.append((char) ('a' + random.nextInt(26)));
    }
    return text.toString();
  }

  /**
   * @param httpClientDebug liga o {@code DEBUG} do HttpClient, para o controle que mostra o que ele
   *     registraria
   */
  public static OutboundLogScan run(boolean httpClientDebug) {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    Logger httpClient = context.getLogger(HTTP_CLIENT_LOGGER);
    Level rootLevel = root.getLevel();
    Level httpClientLevel = httpClient.getLevel();
    OutboundLogScan scan = new OutboundLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      root.setLevel(Level.DEBUG);
      if (httpClientDebug) {
        httpClient.setLevel(Level.DEBUG);
      }
      scan.exercise();
      scan.lines.addAll(captured.lines());
    } finally {
      root.setLevel(rootLevel);
      httpClient.setLevel(httpClientLevel);
    }
    scan.registry
        .getMeters()
        .forEach(meter -> {
          scan.metricTags.add(meter.getId().getName());
          meter
              .getId()
              .getTags()
              .forEach(tag -> scan.metricTags.add(tag.getKey() + "=" + tag.getValue()));
        });
    return scan;
  }

  private TestOutbound outbound(Integer... ports) {
    return TestOutbound.outsideLocalMode()
        .ports(ports)
        .lookup(host -> List.of(STAND_IN))
        .asPublic(STAND_IN)
        .tls(TestTls.get().client)
        .registry(registry);
  }

  private String url(String domain, int port) {
    return "https://"
        + canaries.get("host")
        + "."
        + domain
        + ":"
        + port
        + "/"
        + canaries.get("path")
        + "?a="
        + canaries.get("query");
  }

  private void exercise() {
    String body = canaries.get("body");
    String header = "X-Canario: " + canaries.get("response header") + "\r\n";
    String close = "Connection: close\r\n" + header;
    String withBody = close + "Content-Length: " + body.length() + "\r\n\r\n" + body;
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      int port = server.port();

      // O destino responde: entregue, recusado, redirecionado, cabeçalho e corpo grandes demais
      for (String response :
          List.of(
              "HTTP/1.1 200 OK\r\n" + withBody,
              "HTTP/1.1 500 " + body + "\r\n" + withBody,
              "HTTP/1.1 302 "
                  + body
                  + "\r\nLocation: https://"
                  + canaries.get("location")
                  + ".example.com/\r\n"
                  + withBody,
              "HTTP/1.1 200 OK\r\n" + header.repeat(400) + withBody,
              body + "\r\n\r\n")) {
        server.script(HookServer.closing(response));
        send(outbound(port), port, TestTls.HOOKS_HOST);
      }
      String large = body.repeat(4000);
      server.script(
          HookServer.closing(
              "HTTP/1.1 200 OK\r\n"
                  + close
                  + "Content-Length: "
                  + large.length()
                  + "\r\n\r\n"
                  + large));
      send(outbound(port), port, TestTls.HOOKS_HOST);

      // Prazo vencido no meio do corpo
      server.script(out -> {
        HookServer.ascii(
            out, "HTTP/1.1 200 OK\r\n" + header + "Content-Length: 999\r\n\r\n" + body);
        Thread.sleep(10_000);
        return false;
      });
      send(outbound(port).attempt(Duration.ofMillis(500)), port, TestTls.HOOKS_HOST);

      // Nome que o certificado não cobre
      server.script(HookServer.keepingAlive());
      send(outbound(port), port, "example.com");

      // Endereço interno, sozinho e misturado
      send(outbound(port).lookup(host -> List.of(INTERNAL)), port, TestTls.HOOKS_HOST);
      send(outbound(port).lookup(host -> List.of(STAND_IN, INTERNAL)), port, TestTls.HOOKS_HOST);

      // Nome que não resolve e consulta que falha com texto
      send(
          outbound(port)
              .lookup(host -> {
                throw new UnknownHostException(host + " " + canaries.get("lookup"));
              }),
          port,
          TestTls.HOOKS_HOST);
      send(
          outbound(port)
              .lookup(host -> {
                throw new IllegalStateException(host + " " + canaries.get("lookup"));
              }),
          port,
          TestTls.HOOKS_HOST);

      // Porta lida com uma lista e recusada no cliente
      OutboundUrl listed = outbound(port).build().read(url(TestTls.HOOKS_HOST, port));
      send(outbound(443), listed);
    }

    // Ninguém na porta: o receptor já fechou
    HookServer closed = HookServer.https(HookServer.keepingAlive());
    int free = closed.port();
    closed.close();
    send(outbound(free), free, TestTls.HOOKS_HOST);

    // URL recusada na leitura
    OutboundClients clients = outbound(443).build();
    String host = canaries.get("host");
    String path = canaries.get("path");
    for (String refused :
        List.of(
            "http://" + host + ".example.com/" + path,
            "https://" + host + "@example.com/" + path,
            "https://" + host + ".internal/" + path,
            "https://" + host + "/" + path,
            "https://" + host + ".example.com:8443/" + path,
            "https://" + host + ".example.com/ " + path,
            "https://" + host + ".example.com/{" + path,
            "https://" + host + ".example.com/#" + path,
            "https://127.0.0.1/" + path,
            path,
            "https://example.com/" + path.repeat(200))) {
      try {
        clients.read(refused);
        outcomes.add("accepted");
      } catch (RefusedUrlException e) {
        outcomes.add("url " + e.reason().value());
        record(e);
      }
    }
  }

  private void send(TestOutbound outbound, int port, String domain) {
    send(outbound, outbound.build().read(url(domain, port)));
  }

  /** Pelas duas formas do cliente: a que descarta o corpo e a que o devolve. */
  private void send(TestOutbound outbound, OutboundUrl url) {
    OutboundClients clients = outbound.build();
    OutboundPost post =
        new OutboundPost(
            url,
            "application/json",
            Map.of("X-Assinatura", canaries.get("request header")),
            canaries.get("request body").getBytes(StandardCharsets.UTF_8));
    exceptionTexts.add(url + " " + post);
    try (OutboundHttp http = clients.webhook()) {
      outcomes.add("status " + http.send(post));
    } catch (OutboundException e) {
      outcomes.add(e.reason().value());
      record(e);
    }
    Duration total = Duration.ofSeconds(1);
    try (OutboundHttp http =
        clients.open(
            OutboundUse.TSA, new OutboundLimits(total, total, total, 64 * 1024, 32, 128))) {
      OutboundReply reply = http.exchange(post);
      outcomes.add("status " + reply.status());
      exceptionTexts.add(reply.toString());
    } catch (OutboundException e) {
      outcomes.add(e.reason().value());
      record(e);
    }
  }

  private void record(RuntimeException failure) {
    StringWriter text = new StringWriter();
    failure.printStackTrace(new PrintWriter(text));
    exceptionTexts.add(text.toString());
    // Quem chama registra a exceção que recebeu
    LoggerFactory.getLogger("io.github.okeimind.webhooks.caller").warn("caller failed", failure);
  }
}
