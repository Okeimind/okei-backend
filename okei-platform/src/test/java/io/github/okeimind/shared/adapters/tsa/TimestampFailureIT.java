package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static io.github.okeimind.shared.TimestampEnvironment.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampException;
import io.github.okeimind.shared.TimestampNotConfiguredException;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.TimestampUnavailableException.Reason;
import io.github.okeimind.shared.adapters.tsa.TimestampResponseVerifier.Expected;
import io.github.okeimind.shared.adapters.tsa.TimestampResponseVerifier.SkewHolder;
import io.github.okeimind.shared.adapters.tsa.TimestampResponseVerifier.Verified;
import io.github.okeimind.shared.outbound.TestOutbound;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

/**
 * Falhas da TSA e respostas hostis: cada uma vira uma subclasse de {@link TimestampException} com a
 * classe certa (indisponível, recusada ou inválida), e nenhuma outra exceção sai da porta. Os
 * prazos são curtos e configurados no teste; nenhum teste espera segundos.
 */
class TimestampFailureIT {

  private static final MutableClock CLOCK = new MutableClock(TsaTestPki.START, ZoneOffset.UTC);
  private static final Duration CONNECT = Duration.ofMillis(300);
  private static final Duration READ = Duration.ofMillis(600);
  private static final DataSize MAX = DataSize.ofKilobytes(256);

  private static TsaTestPki fixtures;
  private static SpyTsa spy;

  @BeforeAll
  static void start() {
    fixtures = TsaTestPki.get();
    spy = SpyTsa.http(SpyTsa.status(500, Map.of(), new byte[0]));
  }

  @AfterAll
  static void stop() {
    spy.close();
  }

  @BeforeEach
  void reset() {
    CLOCK.set(TsaTestPki.START);
    spy.clear();
  }

  // Indisponível, com retry

  @Test
  void connectionRefusedIsUnavailable() throws IOException {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = socket.getLocalPort();
    }
    assertUnavailable(
        call(URI.create("http://127.0.0.1:" + port + "/tsa")), Reason.CONNECTION_FAILED);
  }

  @Test
  void connectionThatNeverOpensIsCutByTheConnectTimeout() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      List<Socket> filling = fillBacklog(socket.getLocalPort());
      try {
        assertUnavailable(
            call(URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/tsa")),
            Reason.CONNECT_TIMEOUT);
      } finally {
        for (Socket s : filling) {
          s.close();
        }
      }
    }
  }

  @Test
  void tsaThatNeverAnswersIsCutByTheReadTimeout() {
    try (RawServer server = new RawServer((out, written) -> Thread.sleep(5_000))) {
      assertUnavailable(call(server.uri()), Reason.READ_TIMEOUT);
    }
  }

  @Test
  void tsaThatAnswersOneByteAtATimeIsCutByTheReadTimeout() {
    try (RawServer server =
        new RawServer((out, written) -> {
          RawServer.writeAscii(
              out,
              "HTTP/1.1 200 OK\r\nContent-Type: application/timestamp-reply\r\n"
                  + "Content-Length: 1000\r\n\r\n");
          for (int i = 0; i < 1000; i++) {
            out.write(0x30);
            out.flush();
            written.incrementAndGet();
            Thread.sleep(50);
          }
        })) {
      long started = System.nanoTime();
      assertUnavailable(call(server.uri()), Reason.READ_TIMEOUT);
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
      assertThat(server.written.get()).isLessThan(1000);
    }
  }

  /**
   * O prazo da troca é a soma dos dois. A resposta goteja por mais que o prazo de leitura, com cada
   * byte dentro dele, e chega inteira: a falha é do conteúdo, e não do prazo.
   */
  @Test
  void slowAnswerWithinTheSumOfTheDeadlinesIsReadWhole() {
    try (RawServer server =
            new RawServer((out, written) -> {
              RawServer.writeAscii(
                  out,
                  "HTTP/1.1 200 OK\r\nContent-Type: application/timestamp-reply\r\n"
                      + "Content-Length: 30\r\n\r\n");
              for (int i = 0; i < 30; i++) {
                Thread.sleep(100);
                out.write(0x30);
                out.flush();
              }
            });
        TsaTimestampAdapter port =
            PortBuilder.with(CLOCK)
                .production(server.uri(), fixtures.anchorOf(fixtures.production))
                .connectTimeout(Duration.ofSeconds(60))
                .readTimeout(Duration.ofSeconds(2))
                .maxResponseSize(MAX)
                .build()) {
      assertUnavailable(invoke(port, PRODUCTION), Reason.MALFORMED_RESPONSE);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {500, 502, 504, 505})
  void serverErrorIsUnavailable(int status) {
    spy.behavior(SpyTsa.status(status, Map.of(), "erro".getBytes()));
    assertUnavailable(call(spy.uri()), Reason.HTTP_STATUS);
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 503})
  void throttlingWithoutRetryAfterIsUnavailableWithoutWait(int status) {
    spy.behavior(SpyTsa.status(status, Map.of(), new byte[0]));
    TimestampUnavailableException failure = assertUnavailable(call(spy.uri()), Reason.HTTP_STATUS);
    assertThat(failure.retryAfter()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 503})
  void retryAfterInSecondsGoesWithTheException(int status) {
    spy.behavior(SpyTsa.status(status, Map.of("Retry-After", "120"), new byte[0]));
    assertThat(assertUnavailable(call(spy.uri()), Reason.HTTP_STATUS).retryAfter())
        .contains(Duration.ofSeconds(120));
  }

  @Test
  void retryAfterAsAnHttpDateCountsFromTheInjectedClock() {
    String date =
        DateTimeFormatter.RFC_1123_DATE_TIME.format(
            CLOCK.instant().plusSeconds(90).atZone(ZoneOffset.UTC));
    spy.behavior(SpyTsa.status(503, Map.of("Retry-After", date), new byte[0]));
    assertThat(assertUnavailable(call(spy.uri()), Reason.HTTP_STATUS).retryAfter())
        .contains(Duration.ofSeconds(90));
  }

  @Test
  void retryAfterAboveTheCeilingIsCapped() {
    spy.behavior(SpyTsa.status(429, Map.of("Retry-After", "86400"), new byte[0]));
    assertThat(assertUnavailable(call(spy.uri()), Reason.HTTP_STATUS).retryAfter())
        .contains(Duration.ofMinutes(10));
  }

  @ParameterizedTest
  @ValueSource(strings = {"soon", "-5", "0", "1.5", "Mon, 32 Foo 2026 99:00:00 GMT"})
  void invalidRetryAfterIsIgnored(String value) {
    spy.behavior(SpyTsa.status(503, Map.of("Retry-After", value), new byte[0]));
    assertThat(assertUnavailable(call(spy.uri()), Reason.HTTP_STATUS).retryAfter()).isEmpty();
  }

  @Test
  void emptyResponseIsUnavailable() {
    spy.behavior(SpyTsa.status(200, Map.of(), new byte[0]));
    assertUnavailable(call(spy.uri()), Reason.MALFORMED_RESPONSE);
  }

  @Test
  void truncatedResponseIsUnavailable() {
    byte[] full =
        TokenMinter.granted(
            TsaTestPki.tsaOf(fixtures.production),
            new TokenMinter.Fields(
                org.bouncycastle.asn1.nist.NISTObjectIdentifiers.id_sha256,
                new byte[32],
                java.math.BigInteger.ONE,
                CLOCK.instant(),
                TokenMinter.POLICY));
    try (RawServer server =
        new RawServer((out, written) -> {
          RawServer.writeAscii(
              out, "HTTP/1.1 200 OK\r\nContent-Length: " + full.length + "\r\n\r\n");
          out.write(full, 0, full.length / 2);
          out.flush();
        })) {
      assertThat(call(server.uri())).isInstanceOf(TimestampUnavailableException.class);
    }
    spy.behavior(SpyTsa.status(200, Map.of(), java.util.Arrays.copyOf(full, full.length / 2)));
    assertUnavailable(call(spy.uri()), Reason.MALFORMED_RESPONSE);
  }

  @Test
  void responseThatIsNotDerIsUnavailable() {
    spy.behavior(SpyTsa.status(200, Map.of(), "<html>erro</html>".getBytes()));
    assertUnavailable(call(spy.uri()), Reason.MALFORMED_RESPONSE);
    spy.behavior(SpyTsa.status(200, Map.of(), TokenMinter.notATimestampResponse()));
    assertUnavailable(call(spy.uri()), Reason.MALFORMED_RESPONSE);
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        PKIFailureInfo.systemFailure,
        PKIFailureInfo.timeNotAvailable,
        PKIFailureInfo.systemUnavail
      })
  void transientFailureStatusIsUnavailable(int failInfo) {
    spy.behavior(
        SpyTsa.status(200, Map.of(), TokenMinter.status(PKIStatus.REJECTION, failInfo, "busy")));
    assertUnavailable(call(spy.uri()), Reason.TSA_UNAVAILABLE);
  }

  @Test
  void waitingStatusIsUnavailable() {
    spy.behavior(SpyTsa.status(200, Map.of(), TokenMinter.status(PKIStatus.WAITING, 0, null)));
    assertUnavailable(call(spy.uri()), Reason.TSA_UNAVAILABLE);
  }

  @Test
  void responseLargerThanTheLimitIsCutWithoutReadingTheRest() {
    long total = 64L * 1024 * 1024;
    try (RawServer server =
        new RawServer((out, written) -> {
          RawServer.writeAscii(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
          byte[] chunk = new byte[16 * 1024];
          String size = Integer.toHexString(chunk.length) + "\r\n";
          while (written.get() < total) {
            RawServer.writeAscii(out, size);
            out.write(chunk);
            RawServer.writeAscii(out, "\r\n");
            written.addAndGet(chunk.length);
          }
          RawServer.writeAscii(out, "0\r\n\r\n");
        })) {
      assertUnavailable(call(server.uri()), Reason.RESPONSE_TOO_LARGE);
      assertThat(server.written.get()).isLessThan(total);
    }
  }

  @Test
  void declaredLengthAboveTheLimitIsRefusedBeforeReading() {
    spy.behavior(SpyTsa.status(200, Map.of(), new byte[(int) MAX.toBytes() + 1]));
    assertUnavailable(call(spy.uri()), Reason.RESPONSE_TOO_LARGE);
  }

  @Test
  void responseAtTheLimitIsReadAndThenChecked() {
    spy.behavior(SpyTsa.status(200, Map.of(), new byte[(int) MAX.toBytes()]));
    assertUnavailable(call(spy.uri()), Reason.MALFORMED_RESPONSE);
  }

  // Recusada, sem retry

  @ParameterizedTest
  @ValueSource(
      ints = {
        PKIFailureInfo.badAlg,
        PKIFailureInfo.badRequest,
        PKIFailureInfo.badDataFormat,
        PKIFailureInfo.unacceptedPolicy,
        PKIFailureInfo.unacceptedExtension,
        0
      })
  void rejectionByTheTsaIsRejected(int failInfo) {
    spy.behavior(
        SpyTsa.status(200, Map.of(), TokenMinter.status(PKIStatus.REJECTION, failInfo, "no")));
    TimestampException failure = call(spy.uri());
    assertThat(failure)
        .isInstanceOfSatisfying(
            TimestampRejectedException.class,
            e -> assertThat(e.kind()).isEqualTo(TimestampRejectedException.Reason.REJECTED_BY_TSA));
    assertThat(failure.retryable()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(ints = {400, 401, 403, 404, 405, 413, 415, 451})
  void clientErrorOtherThan429IsRejected(int status) {
    spy.behavior(SpyTsa.status(status, Map.of(), "recusado".getBytes()));
    TimestampException failure = call(spy.uri());
    assertThat(failure)
        .isInstanceOfSatisfying(
            TimestampRejectedException.class,
            e -> assertThat(e.kind()).isEqualTo(TimestampRejectedException.Reason.HTTP_STATUS));
    assertThat(failure.retryable()).isFalse();
  }

  // Inválida

  @Test
  void grantedWithoutTokenIsInvalid() {
    spy.behavior(SpyTsa.status(200, Map.of(), TokenMinter.grantedWithoutToken()));
    assertThat(call(spy.uri()))
        .isInstanceOfSatisfying(
            InvalidTimestampException.class,
            e -> assertThat(e.kind()).isEqualTo(InvalidTimestampException.Reason.NO_TOKEN));
  }

  @Test
  void unexpectedFailureInsideThePortLeavesAsUnavailableWithoutItsText() {
    String canary = "falha inesperada " + java.util.UUID.randomUUID();
    spy.behavior(TimestampAttackIT.valid(fixtures.production));
    TsaEndpoint endpoint =
        TsaEndpoint.read(
            PRODUCTION,
            PortBuilder.endpoint(spy.uri(), fixtures.anchorOf(fixtures.production)),
            TestOutbound.localMode().build());
    TimestampResponseVerifier failing =
        new TimestampResponseVerifier(CLOCK, Duration.ofMinutes(5)) {
          @Override
          Verified verify(byte[] response, Expected expected, SkewHolder skew) {
            throw new IllegalStateException(canary);
          }
        };
    try (TsaTimestampAdapter port =
        new TsaTimestampAdapter(
            Map.of(PRODUCTION, endpoint),
            TsaHttpClient.open(
                PortBuilder.with(CLOCK)
                    .connectTimeout(CONNECT)
                    .readTimeout(READ)
                    .maxResponseSize(MAX)
                    .properties(),
                CLOCK,
                TestOutbound.localMode().build()),
            failing,
            new TsaMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))) {
      TimestampException failure = invoke(port, PRODUCTION);

      assertUnavailable(failure, Reason.MALFORMED_RESPONSE);
      assertThat(failure.getMessage()).doesNotContain(canary);
      assertThat(failure.getCause()).isNull();
    }
  }

  // Configuração

  @Test
  void environmentWithoutConfigurationFailsClosedWithoutUsingTheOther() {
    try (TsaTimestampAdapter port =
        PortBuilder.with(CLOCK)
            .production(spy.uri(), fixtures.anchorOf(fixtures.production))
            .build()) {
      TimestampException failure = invoke(port, SANDBOX);
      assertThat(failure).isInstanceOf(TimestampNotConfiguredException.class);
      assertThat(failure.retryable()).isFalse();
      assertThat(spy.received()).isEmpty();
    }
  }

  // Apoio

  private static TimestampException call(URI url) {
    try (TsaTimestampAdapter port =
        PortBuilder.with(CLOCK)
            .production(url, fixtures.anchorOf(fixtures.production))
            .connectTimeout(CONNECT)
            .readTimeout(READ)
            .maxResponseSize(MAX)
            .build()) {
      return invoke(port, PRODUCTION);
    }
  }

  /** Chama a porta e devolve a falha; o teste falha se ela não for uma TimestampException. */
  static TimestampException invoke(TsaTimestampAdapter port, TimestampEnvironment environment) {
    try {
      port.timestamp(environment, "SHA-256", new byte[32]);
    } catch (TimestampException e) {
      return e;
    } catch (Throwable e) {
      fail("a porta deixou escapar " + e.getClass().getName());
    }
    return fail("a porta devolveu um carimbo");
  }

  private static TimestampUnavailableException assertUnavailable(
      TimestampException failure, Reason reason) {
    assertThat(failure)
        .isInstanceOfSatisfying(
            TimestampUnavailableException.class, e -> assertThat(e.kind()).isEqualTo(reason));
    assertThat(failure.retryable()).isTrue();
    return (TimestampUnavailableException) failure;
  }

  /**
   * Enche a fila de conexões pendentes do socket que não aceita conexões, até uma nova tentativa
   * esgotar o prazo: a partir daí, a próxima conexão também fica sem resposta.
   */
  private static List<Socket> fillBacklog(int port) throws IOException {
    List<Socket> sockets = new ArrayList<>();
    for (int i = 0; i < 64; i++) {
      Socket socket = new Socket();
      try {
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 100);
        sockets.add(socket);
      } catch (SocketTimeoutException e) {
        socket.close();
        return sockets;
      }
    }
    throw new IllegalStateException("could not fill the connection backlog");
  }
}
