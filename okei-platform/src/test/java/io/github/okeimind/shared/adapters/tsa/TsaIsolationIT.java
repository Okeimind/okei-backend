package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static io.github.okeimind.shared.TimestampEnvironment.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundException;
import io.github.okeimind.shared.outbound.OutboundHttp;
import io.github.okeimind.shared.outbound.OutboundPost;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.hc.core5.pool.ConnPoolControl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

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
    try (RawServer slow = new RawServer(drip(dripping, release));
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

  /** O contrário: a TSA esgotada falha no prazo dela, e o webhook continua entregando. */
  @ParameterizedTest(name = "{0} consultas de DNS presas e {1} conexões em gotas")
  @CsvSource({"32, 0, 2, READ_TIMEOUT", "0, 128, 60, CONNECTION_FAILED"})
  void exhaustedTsaClientDoesNotStopTheWebhooks(
      int hungLookups,
      int slowConnections,
      int readSeconds,
      TimestampUnavailableException.Reason reason)
      throws Exception {
    TsaTestPki fixtures = TsaTestPki.get();
    CountDownLatch busy = new CountDownLatch(hungLookups + slowConnections);
    CountDownLatch release = new CountDownLatch(1);
    OutboundClients clients =
        TestOutbound.localMode()
            .lookup(host -> {
              if (host.equals(HUNG_HOST)) {
                busy.countDown();
                awaitUninterruptibly(release);
              }
              return List.of(LOOPBACK);
            })
            .build();
    try (RawServer slow = new RawServer(drip(busy, release));
        RawServer receiver =
            new RawServer((out, written) ->
                RawServer.writeAscii(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"));
        OutboundHttp webhook = clients.webhook();
        TsaTimestampAdapter port =
            TsaTimestampAdapter.create(
                PortBuilder.with(CLOCK)
                    .connectTimeout(Duration.ofSeconds(2))
                    .readTimeout(Duration.ofSeconds(readSeconds))
                    .production(
                        at(hungLookups > 0 ? HUNG_HOST : SLOW_HOSTS.get(0), slow),
                        fixtures.anchorOf(fixtures.production))
                    .sandbox(at(SLOW_HOSTS.get(1), slow), fixtures.anchorOf(fixtures.sandbox))
                    .properties(),
                CLOCK,
                new SimpleMeterRegistry(),
                clients);
        ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        for (int i = 0; i < hungLookups + slowConnections; i++) {
          TimestampEnvironment environment = hungLookups > 0 || i % 2 == 0 ? PRODUCTION : SANDBOX;
          callers.submit(() -> {
            while (release.getCount() > 0) {
              try {
                port.timestamp(environment, "SHA-256", new byte[32]);
              } catch (TimestampUnavailableException e) {
                // de novo, até a liberação
              }
            }
          });
        }
        assertThat(busy.await(60, TimeUnit.SECONDS)).as("vagas da TSA ocupadas").isTrue();

        assertThatExceptionOfType(TimestampUnavailableException.class)
            .isThrownBy(() -> port.timestamp(PRODUCTION, "SHA-256", new byte[32]))
            .satisfies(e -> assertThat(e.kind()).isEqualTo(reason));
        assertThat(send(clients, webhook, "127.0.0.3", receiver.uri().getPort())).isEqualTo(200);
      } finally {
        release.countDown();
        callers.shutdownNow();
      }
    }
  }

  /** Nada do que se esgota é o mesmo objeto, e cada instância segue as próprias propriedades. */
  @Test
  void clientsShareNoExecutorAndNoPool() {
    TsaTestPki fixtures = TsaTestPki.get();
    OutboundClients clients = TestOutbound.localMode().capacity(3, 10).build();
    try (OutboundHttp webhook = clients.webhook();
        TsaTimestampAdapter port =
            TsaTimestampAdapter.create(
                PortBuilder.with(CLOCK)
                    .capacity(5, 20)
                    .production(
                        URI.create("http://127.0.0.1:1/tsa"),
                        fixtures.anchorOf(fixtures.production))
                    .properties(),
                CLOCK,
                new SimpleMeterRegistry(),
                clients)) {
      Object tsa = field(field(port, "http"), "http");
      assertThat(tsa).isInstanceOf(OutboundHttp.class).isNotSameAs(webhook);
      for (String resource : List.of("lookups", "deadlines", "client")) {
        assertThat(field(tsa, resource)).as(resource).isNotSameAs(field(webhook, resource));
      }
      assertThat(field(field(tsa, "client"), "connManager"))
          .isNotSameAs(field(field(webhook, "client"), "connManager"));
      assertCapacity(webhook, 3, 10);
      assertCapacity(tsa, 5, 20);
    }
  }

  private static void assertCapacity(Object http, int lookups, int connections) {
    ThreadPoolExecutor dns = (ThreadPoolExecutor) field(http, "lookups");
    assertThat(dns.getMaximumPoolSize()).isEqualTo(lookups);
    ConnPoolControl<?> pool = (ConnPoolControl<?>) field(field(http, "client"), "connManager");
    assertThat(pool.getMaxTotal()).isEqualTo(connections);
    assertThat(pool.getDefaultMaxPerRoute()).isEqualTo(connections / 2);
  }

  private static Object field(Object owner, String name) {
    return Objects.requireNonNull(ReflectionTestUtils.getField(owner, name), name);
  }

  private static URI at(String host, RawServer server) {
    return URI.create("http://" + host + ":" + server.uri().getPort() + "/tsa");
  }

  /** Resposta que nunca termina: um byte a cada 200 ms, até a liberação. */
  private static RawServer.Script drip(CountDownLatch started, CountDownLatch release) {
    return (out, written) -> {
      RawServer.writeAscii(out, "HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n");
      started.countDown();
      while (!release.await(200, TimeUnit.MILLISECONDS)) {
        out.write('a');
        out.flush();
      }
    };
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
