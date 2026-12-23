package io.github.okeimind.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Parte HTTP da atomicidade do outbox: repetição de um {@code POST} idempotente depois de falha de
 * rede no {@code COMMIT}, pelo endpoint de teste da idempotência. O cliente perde a resposta e
 * repete com a mesma {@code Idempotency-Key}; depois das duas chamadas existem exatamente um evento
 * de trilha e um de outbox, tanto quando o primeiro {@code COMMIT} foi executado quanto quando não
 * foi. No segundo caso a repetição cria, e só ela cria. A outra parte, com quedas da conexão em
 * cada ponto da transação, é o {@code OutboxAtomicityIT} do módulo {@code webhooks}.
 */
@Import({OutboxTestController.class, OutboxAtomicityIT.Replay.class})
class OutboxAtomicityIT extends IdempotencyTestBase {

  static final String ENVELOPES = "/v1/test/outbox/envelopes";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    IdempotencyTestDatabase.register(registry, 2, 4);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Replay {
    @Bean
    ReplayReader outboxEnvelopeReplayReader(DataSource dataSource) {
      return OutboxTestController.replayReader(dataSource);
    }
  }

  private List<String> events() {
    return db.strings(
        "SELECT o.envelope_id || ' ' || o.sequence || ' ' || o.type FROM public.outbox_event o"
            + " WHERE o.account_id = ? ORDER BY 1",
        db.x1);
  }

  private long trail(String envelope) {
    return Long.parseLong(
        db.strings(
                "SELECT count(*) FROM public.audit_event WHERE scope_type = 'envelope'"
                    + " AND scope_id = ?::uuid",
                envelope)
            .getFirst());
  }

  /**
   * Envia o {@code POST} por um socket próprio e fecha o socket sem ler a resposta: o cliente perde
   * a resposta, e o servidor segue até o {@code COMMIT}.
   */
  private void postAndLoseTheResponse(String key) throws IOException {
    try (Socket socket = new Socket("localhost", port)) {
      String request =
          "POST "
              + ENVELOPES
              + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: "
              + IdempotencyTestDatabase.bearer(db.x1Key)
              + "\r\n"
              + KEY
              + ": "
              + key
              + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
      OutputStream out = socket.getOutputStream();
      out.write(request.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      socket.shutdownOutput();
    }
  }

  /** Repete com a mesma chave até sair da trava da primeira chamada, com teto de tentativas. */
  private HttpResponse<String> repeat(String key) {
    for (int attempt = 0; attempt < 500; attempt++) {
      HttpResponse<String> response =
          post(ENVELOPES, headers(IdempotencyTestDatabase.bearer(db.x1Key), KEY, key), null);
      if (response.statusCode() != 409) {
        return response;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("the key stayed in use");
  }

  @Test
  void repetitionAfterTheCommitWasExecutedWritesNoNewEvent() throws Exception {
    String key = "outbox-" + UUID.randomUUID();
    List<String> before = events();
    int calls = OutboxTestController.BUSINESS_CALLS.get();

    postAndLoseTheResponse(key);
    // O primeiro pedido segue no servidor depois que o cliente fecha o socket. A repetição só sai
    // depois que o COMMIT dele aparece no banco, com teto de espera: o teste prova que o primeiro
    // COMMIT executou antes da repetição.
    List<String> first = awaitEvents(before.size() + 1);
    assertThat(first).as("primeiro COMMIT antes da repetição").hasSize(before.size() + 1);
    assertThat(OutboxTestController.BUSINESS_CALLS.get()).isEqualTo(calls + 1);
    List<String> created = new ArrayList<>(first);
    created.removeAll(before);
    String firstEnvelope = created.getFirst().split(" ")[0];

    HttpResponse<String> again = repeat(key);

    assertThat(again.statusCode()).isEqualTo(201);
    String envelope = id(again);
    assertThat(envelope)
        .as("a repetição devolve o envelope do primeiro pedido")
        .isEqualTo(firstEnvelope);
    assertThat(events()).isEqualTo(first);
    assertThat(first).contains(envelope + " 1 envelope.created");
    assertThat(trail(envelope)).isEqualTo(1);
    assertThat(OutboxTestController.BUSINESS_CALLS.get()).isEqualTo(calls + 1);
  }

  /** Eventos de outbox da conta até chegarem ao tamanho dado, com teto de 30 s. */
  private List<String> awaitEvents(int size) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    List<String> current = events();
    while (current.size() < size && System.nanoTime() < deadline) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
      current = events();
    }
    return current;
  }

  @Test
  void repetitionAfterTheCommitFailedCreatesTheOnlyEvent() {
    String key = "outbox-" + UUID.randomUUID();
    List<String> before = events();
    int calls = OutboxTestController.BUSINESS_CALLS.get();

    HttpResponse<String> failed =
        post(
            ENVELOPES,
            headers(
                IdempotencyTestDatabase.bearer(db.x1Key),
                KEY,
                key,
                IdempotencyTestController.FAIL,
                "at-commit"),
            null);
    assertThat(failed.statusCode()).isEqualTo(500);
    assertThat(events()).isEqualTo(before);

    HttpResponse<String> again = repeat(key);
    assertThat(again.statusCode()).isEqualTo(201);
    String envelope = id(again);
    List<String> after = events();
    assertThat(after).hasSize(before.size() + 1);
    assertThat(after).contains(envelope + " 1 envelope.created");
    assertThat(trail(envelope)).isEqualTo(1);
    assertThat(OutboxTestController.BUSINESS_CALLS.get()).isEqualTo(calls + 2);

    HttpResponse<String> third = repeat(key);
    assertThat(id(third)).isEqualTo(envelope);
    assertThat(events()).hasSize(before.size() + 1);
  }
}
