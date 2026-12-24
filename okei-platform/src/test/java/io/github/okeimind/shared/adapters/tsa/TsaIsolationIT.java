package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundException;
import io.github.okeimind.shared.outbound.OutboundHttp;
import io.github.okeimind.shared.outbound.OutboundPost;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Integrador que prende tudo o que a instância dos webhooks tem: a TSA, criada a partir dos mesmos
 * {@link OutboundClients}, continua carimbando.
 *
 * <p>Uma consulta presa ocupa também a vaga de conexão da tentativa. Por isso as 32 consultas e as
 * 128 conexões em gotas não cabem juntas, e cada caso enche as 128 vagas de um jeito.
 */
class TsaIsolationIT {

  private static final Clock CLOCK = Clock.fixed(TsaTestPki.START, ZoneOffset.UTC);
  private static final InetAddress LOOPBACK = TestOutbound.address("127.0.0.1");
  private static final String HUNG_HOST = "127.9.9.9";
  private static final Duration LONG = Duration.ofSeconds(120);

  /** Cada nome tem até 64 conexões; os dois juntos chegam às 128 do cliente. */
  private static final List<String> SLOW_HOSTS = List.of("127.0.0.1", "127.0.0.2");

  @ParameterizedTest(name = "{0} consultas de DNS presas e {1} conexões em gotas")
  @CsvSource({"32, 96", "0, 128"})
  void exhaustedWebhookClientDoesNotStopTheTsa(int hungLookups, int slowConnections)
      throws Exception {
    TsaTestPki fixtures = TsaTestPki.get();
    CountDownLatch lookingUp = new CountDownLatch(hungLookups);
    CountDownLatch dripping = new CountDownLatch(slowConnections);
    CountDownLatch release = new CountDownLatch(1);
    RawServer.Script drip =
        (out, written) -> {
          RawServer.writeAscii(out, "HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n");
          dripping.countDown();
          while (!release.await(200, TimeUnit.MILLISECONDS)) {
            out.write('a');
            out.flush();
          }
        };
    OutboundClients clients =
        TestOutbound.localMode()
            .attempt(LONG)
            .connect(Duration.ofSeconds(2))
            .lookup(host -> {
              if (host.equals(HUNG_HOST)) {
                lookingUp.countDown();
                awaitUninterruptibly(release);
              }
              return List.of(LOOPBACK);
            })
            .build();
    try (RawServer slow = new RawServer(drip);
        SpyTsa tsa = SpyTsa.http(TimestampAttackIT.valid(fixtures.production));
        OutboundHttp webhook = clients.webhook();
        TsaTimestampAdapter port =
            TsaTimestampAdapter.create(
                PortBuilder.with(CLOCK)
                    .production(tsa.uri(), fixtures.anchorOf(fixtures.production))
                    .properties(),
                CLOCK,
                new SimpleMeterRegistry(),
                clients);
        ExecutorService integrator = Executors.newVirtualThreadPerTaskExecutor()) {
      int slowPort = slow.uri().getPort();
      try {
        for (int i = 0; i < slowConnections; i++) {
          String host = SLOW_HOSTS.get(i % SLOW_HOSTS.size());
          integrator.submit(() -> hold(clients, webhook, host, slowPort, release));
        }
        assertThat(dripping.await(60, TimeUnit.SECONDS)).as("conexões em gotas").isTrue();
        for (int i = 0; i < hungLookups; i++) {
          integrator.submit(() -> hold(clients, webhook, HUNG_HOST, slowPort, release));
        }
        assertThat(lookingUp.await(60, TimeUnit.SECONDS)).as("consultas presas").isTrue();

        // Controle: a instância dos webhooks está mesmo esgotada.
        assertThatThrownBy(() -> send(clients, webhook, "127.0.0.3", tsa.port()))
            .isInstanceOf(OutboundException.class);
        assertThat(tsa.received()).isEmpty();

        TimestampResult result = port.timestamp(PRODUCTION, "SHA-256", new byte[32]);
        assertThat(result.genTime()).isEqualTo(CLOCK.instant());
        assertThat(tsa.received()).hasSize(1);
      } finally {
        release.countDown();
        webhook.close();
        integrator.shutdownNow();
      }
    }
  }

  /** Ocupa uma vaga até a liberação; a tentativa que falha antes disso é refeita. */
  private static void hold(
      OutboundClients clients, OutboundHttp http, String host, int port, CountDownLatch release) {
    while (release.getCount() > 0) {
      try {
        send(clients, http, host, port);
      } catch (OutboundException e) {
        // de novo, até a liberação
      }
    }
  }

  private static int send(OutboundClients clients, OutboundHttp http, String host, int port) {
    return http.send(
        new OutboundPost(
            clients.read("http://" + host + ":" + port + "/okei"),
            "application/json",
            Map.of(),
            new byte[0]));
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    while (true) {
      try {
        latch.await();
        return;
      } catch (InterruptedException e) {
        // a consulta do sistema também ignora a interrupção
      }
    }
  }
}
