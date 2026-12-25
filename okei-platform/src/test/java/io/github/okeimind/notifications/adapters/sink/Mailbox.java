package io.github.okeimind.notifications.adapters.sink;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.testing.LocalPorts;
import io.github.okeimind.testing.LocalPorts.Port;
import io.github.okeimind.testing.LocalProjectOwnership;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Caixa de teste do {@code compose.yaml}: a porta SMTP e a mensagem lida de volta pela API. */
final class Mailbox implements AutoCloseable {

  private static final Duration PATIENCE = Duration.ofSeconds(10);

  private final LocalPorts ports;
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private Mailbox(LocalPorts ports) {
    this.ports = ports;
  }

  /** Sem o Compose deste clone, o teste é pulado, ou falha com {@code okei.local.required}. */
  static Mailbox required(String testName) {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    Path root = module.toAbsolutePath().getParent();
    LocalPorts ports = LocalPorts.of(root);
    LocalProjectOwnership.requireComposeEnvironment(
        testName, root, ports, List.of(Port.SMTP, Port.MAILPIT), List.of("compose.env"), false);
    return new Mailbox(ports);
  }

  String smtpPort() {
    return String.valueOf(URI.create(ports.localhostUrl(Port.SMTP)).getPort());
  }

  /** O texto da mensagem como chegou, com os cabeçalhos. */
  String raw(String providerMessageId) throws Exception {
    long giveUp = System.nanoTime() + PATIENCE.toNanos();
    String id = null;
    while (id == null && System.nanoTime() < giveUp) {
      id = find(providerMessageId + "@okeimind.test");
      if (id == null) {
        Thread.sleep(100);
      }
    }
    assertThat(id).as("mensagem na caixa de teste").isNotNull();
    return get("/api/v1/message/" + id + "/raw");
  }

  private @Nullable String find(String messageId) throws Exception {
    JsonNode found = JsonMapper.shared().readTree(get("/api/v1/messages?limit=200"));
    for (JsonNode message : found.path("messages")) {
      if (message.path("MessageID").asString().equals(messageId)) {
        return message.path("ID").asString();
      }
    }
    return null;
  }

  private String get(String path) throws Exception {
    HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(ports.localhostUrl(Port.MAILPIT) + path))
                .timeout(PATIENCE)
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    assertThat(response.statusCode()).isEqualTo(200);
    return response.body();
  }

  @Override
  public void close() {
    http.close();
  }
}
