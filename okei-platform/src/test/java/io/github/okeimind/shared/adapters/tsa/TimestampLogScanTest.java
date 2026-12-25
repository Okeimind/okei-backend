package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampException;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.tsp.TimeStampRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Varredura do log nos caminhos de falha da porta, com o log configurado como na aplicação ({@code
 * logback-spring.xml} e níveis do {@code application.yml}). A senha da credencial, a URL e o texto
 * de erro devolvido pela espiã levam um canário; nenhuma linha de log nem mensagem de exceção traz
 * o canário, literal, codificado em URL ou em base64.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      TestEnvironments.OUTSIDE_LOCAL_MODE,
      "okei.keystore.datasource.url=" + KeystoreTestSupport.UNUSED_KEYSTORE_URL,
      "okei.keystore.datasource.username=ks_app",
      "okei.keystore.datasource.password=unused",
      "okei.keystore.migration-role=okei_keystore_admin"
    })
@Import(InMemoryKms.class)
@ActiveProfiles("api")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TimestampLogScanTest {

  @DynamicPropertySource
  static void cursorKey(DynamicPropertyRegistry registry) {
    registry.add(HmacKeys.CURSOR_KEY, TestCursorKeys::generated);
    registry.add(HmacKeys.BUCKET_KEY, TestCursorKeys::generated);
    TestPdfGate.register((name, value) -> registry.add(name, () -> value));
  }

  private static final MutableClock CLOCK = new MutableClock(TsaTestPki.START, ZoneOffset.UTC);

  private final String canary = "canario" + new BigInteger(80, new SecureRandom()).toString(36);
  private final String password = "senha" + canary;
  private final List<String> lines = new ArrayList<>();
  private final List<String> exceptionTexts = new ArrayList<>();
  private final List<String> outcomes = new ArrayList<>();

  @BeforeAll
  void exerciseTheFailurePaths() {
    TsaTestPki fixtures = TsaTestPki.get();
    TestTls tls = TestTls.get();
    String errorText = "erro da tsa " + canary;
    try (CapturedLogs captured = CapturedLogs.start();
        SpyTsa spy = SpyTsa.https(tls.server, SpyTsa.status(500, Map.of(), errorText.getBytes()));
        SpyTsa target = SpyTsa.https(tls.server, TimestampAttackIT.valid(fixtures.production))) {
      URI url = URI.create(spy.uri() + "/" + canary);
      try (TsaTimestampAdapter port =
          PortBuilder.with(CLOCK)
              .environment(
                  PRODUCTION,
                  PortBuilder.withCredentials(
                      url, "usuario", password, fixtures.anchorOf(fixtures.production)))
              .connectTimeout(Duration.ofMillis(500))
              .readTimeout(Duration.ofSeconds(2))
              .build()) {
        List<SpyTsa.Behavior> behaviors =
            List.of(
                SpyTsa.status(500, Map.of(), errorText.getBytes()),
                SpyTsa.status(503, Map.of("Retry-After", canary), errorText.getBytes()),
                SpyTsa.status(400, Map.of(), errorText.getBytes()),
                SpyTsa.status(302, Map.of("Location", target.uri() + "/" + canary), new byte[0]),
                SpyTsa.status(200, Map.of(), errorText.getBytes()),
                reply(
                    r -> TokenMinter.status(PKIStatus.REJECTION, PKIFailureInfo.badAlg, errorText)),
                reply(r ->
                    TokenMinter.status(
                        PKIStatus.REJECTION, PKIFailureInfo.systemFailure, errorText)),
                reply(
                    r -> TokenMinter.granted(TsaTestPki.tsaOf(fixtures.other), r, CLOCK.instant())),
                reply(r ->
                    TokenMinter.granted(
                        TsaTestPki.signerOf(fixtures.production, fixtures.production.seal()),
                        r,
                        CLOCK.instant())),
                reply(r ->
                    TokenMinter.granted(
                        TsaTestPki.tsaOf(fixtures.production),
                        TokenMinter.Fields.echo(r, CLOCK.instant()).withNonce(BigInteger.TEN))),
                reply(r ->
                    TokenMinter.granted(
                        TsaTestPki.tsaOf(fixtures.production),
                        TokenMinter.Fields.echo(r, CLOCK.instant())
                            .withDigest(r.getMessageImprintAlgOID(), new byte[32]))),
                reply(r ->
                    TokenMinter.granted(
                        TsaTestPki.tsaOf(fixtures.production),
                        r,
                        CLOCK.instant().plus(Duration.ofHours(1)))),
                TimestampAttackIT.valid(fixtures.production));
        for (SpyTsa.Behavior behavior : behaviors) {
          spy.behavior(behavior);
          for (TimestampEnvironment environment : TimestampEnvironment.values()) {
            try {
              port.timestamp(environment, "SHA-256", TimestampAttackIT.digest(canary));
              outcomes.add("ok");
            } catch (TimestampException e) {
              outcomes.add(e.reason());
              exceptionTexts.add(e.toString());
              exceptionTexts.add(String.valueOf(e.getMessage()));
            }
          }
        }
      }
      try {
        TsaEndpoint.read(
            PRODUCTION,
            new TsaProperties.Endpoint(
                "https://usuario:" + password + "@tsa.example.com/" + canary,
                List.of(fixtures.anchorOf(fixtures.production)),
                null,
                null,
                null),
            TestOutbound.outsideLocalMode().build());
      } catch (IllegalStateException e) {
        exceptionTexts.add(e.getMessage());
      }
      lines.addAll(captured.lines());
    }
  }

  @Test
  void everyFailurePathWasExercised() {
    assertThat(outcomes)
        .contains(
            "http_status",
            "redirect",
            "malformed_response",
            "rejected_by_tsa",
            "tsa_unavailable",
            "untrusted_tsa",
            "invalid_tsa_certificate",
            "nonce_mismatch",
            "message_imprint_mismatch",
            "skew_exceeded",
            "not_configured",
            "ok");
    assertThat(lines).isNotEmpty();
    assertThat(String.join("", lines)).contains("tsa timestamp");
  }

  @Test
  void noCanaryReachesTheLogsNorTheExceptionMessages() {
    List<String> forms =
        List.of(
            canary,
            URLEncoder.encode(canary, StandardCharsets.UTF_8),
            Base64.getEncoder()
                .encodeToString(("usuario:" + password).getBytes(StandardCharsets.UTF_8)),
            Base64.getEncoder().encodeToString(canary.getBytes(StandardCharsets.UTF_8)));
    String output = String.join("", lines) + String.join("\n", exceptionTexts);
    assertThat(forms).allSatisfy(form -> assertThat(output).doesNotContain(form));
    assertThat(output).doesNotContain("127.0.0.1");
  }

  private static SpyTsa.Behavior reply(Function<TimeStampRequest, byte[]> responder) {
    return SpyTsa.reply(responder);
  }
}
