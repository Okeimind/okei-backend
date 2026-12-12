package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampResult;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.time.ZoneOffset;
import java.util.Arrays;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Carimbo pedido à TSA do {@code okei-devtools} ({@code DevPkiHttpServer} com o {@code DevTsa}), no
 * loopback, com relógio simulado. Sem Docker.
 */
class TimestampPortIT {

  private static final MutableClock CLOCK = new MutableClock(TsaTestPki.START, ZoneOffset.UTC);

  private static TestPki pki;
  private static DevTsa devTsa;
  private static DevPkiHttpServer tsaServer;
  private static SpyTsa spy;
  private static TsaTimestampAdapter port;
  private static TsaTimestampAdapter spiedPort;

  @BeforeAll
  static void start() throws Exception {
    TsaTestPki fixtures = TsaTestPki.get();
    pki = fixtures.production;
    devTsa = new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), CLOCK);
    tsaServer = DevPkiHttpServer.startTsa(0, devTsa);
    spy =
        SpyTsa.http((exchange, request) ->
            SpyTsa.send(
                exchange, 200, DevPkiHttpServer.TIMESTAMP_REPLY, devTsa.respond(request.body())));
    port = PortBuilder.with(CLOCK).production(tsaServer.tsaUri(), fixtures.anchorOf(pki)).build();
    spiedPort = PortBuilder.with(CLOCK).production(spy.uri(), fixtures.anchorOf(pki)).build();
  }

  @AfterAll
  static void stop() {
    port.close();
    spiedPort.close();
    tsaServer.close();
    spy.close();
  }

  @ParameterizedTest
  @CsvSource({
    "SHA-256, 2.16.840.1.101.3.4.2.1",
    "SHA-384, 2.16.840.1.101.3.4.2.2",
    "SHA-512, 2.16.840.1.101.3.4.2.3"
  })
  void stampsTheDigestAndReturnsTheCheckedToken(String algorithm, String oid) throws Exception {
    byte[] digest = digest(algorithm, "documento " + algorithm);

    TimestampResult result = port.timestamp(PRODUCTION, algorithm, digest);

    assertThat(result.environment()).isEqualTo(PRODUCTION);
    assertThat(result.genTime()).isEqualTo(CLOCK.instant());
    assertThat(result.policyOid()).isEqualTo(DevTsa.POLICY_OID);
    assertThat(result.digestAlgorithm()).isEqualTo(algorithm);
    assertThat(result.digest()).isEqualTo(digest);
    TimeStampToken token = new TimeStampToken(ContentInfo.getInstance(result.token()));
    assertThat(token.getTimeStampInfo().getMessageImprintAlgOID().getId()).isEqualTo(oid);
    assertThat(token.getTimeStampInfo().getMessageImprintDigest()).isEqualTo(digest);
    assertThat(token.getTimeStampInfo().getGenTime().toInstant()).isEqualTo(CLOCK.instant());
    assertThat(token.getCertificates().getMatches(null)).isNotEmpty();
  }

  @Test
  void requestCarriesCertReqAndAFreshNonceOfAtLeast64Bits() throws Exception {
    spy.clear();
    byte[] digest = digest("SHA-256", "pedido");

    spiedPort.timestamp(PRODUCTION, "SHA-256", digest);
    spiedPort.timestamp(PRODUCTION, "SHA-256", digest);

    assertThat(spy.received()).hasSize(2);
    TimeStampRequest first = spy.received().get(0).timestampRequest();
    TimeStampRequest second = spy.received().get(1).timestampRequest();
    assertThat(first.getCertReq()).isTrue();
    assertThat(first.getMessageImprintDigest()).isEqualTo(digest);
    assertThat(first.getNonce()).isNotNull();
    assertThat(first.getNonce().bitLength()).isGreaterThanOrEqualTo(64);
    assertThat(first.getNonce().signum()).isPositive();
    assertThat(second.getNonce()).isNotEqualTo(first.getNonce());
    assertThat(spy.received().get(0).headers().get("Content-type"))
        .containsExactly("application/timestamp-query");
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"SHA-1", "MD5", "SHA-224", "sha-256", "SHA3-256"})
  void refusesOtherAlgorithmsBeforeOpeningAConnection(String algorithm) {
    spy.clear();

    assertThatThrownBy(() -> spiedPort.timestamp(PRODUCTION, algorithm, new byte[32]))
        .isInstanceOfSatisfying(
            TimestampRejectedException.class,
            e ->
                assertThat(e.kind())
                    .isEqualTo(TimestampRejectedException.Reason.UNSUPPORTED_DIGEST_ALGORITHM));
    assertThat(spy.received()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"SHA-256, 31", "SHA-256, 33", "SHA-256, 0", "SHA-384, 32", "SHA-512, 48"})
  void refusesADigestOfTheWrongLengthBeforeOpeningAConnection(String algorithm, int length) {
    spy.clear();

    assertThatThrownBy(() -> spiedPort.timestamp(PRODUCTION, algorithm, new byte[length]))
        .isInstanceOfSatisfying(
            TimestampRejectedException.class,
            e -> assertThat(e.kind()).isEqualTo(TimestampRejectedException.Reason.INVALID_DIGEST));
    assertThatThrownBy(() -> spiedPort.timestamp(PRODUCTION, algorithm, null))
        .isInstanceOf(TimestampRejectedException.class);
    assertThat(spy.received()).isEmpty();
  }

  @Test
  void theDssTspSourceReturnsTheSameCheckedToken() throws Exception {
    byte[] digest = digest("SHA-256", "selo");

    TimestampBinary binary =
        port.tspSource(PRODUCTION).getTimeStampResponse(DigestAlgorithm.SHA256, digest);

    TimeStampToken token = new TimeStampToken(ContentInfo.getInstance(binary.getBytes()));
    assertThat(token.getTimeStampInfo().getMessageImprintDigest()).isEqualTo(digest);
    assertThat(token.getTimeStampInfo().getGenTime().toInstant()).isEqualTo(CLOCK.instant());
  }

  @Test
  void theDssTspSourceRefusesSha1AndMd5BeforeOpeningAConnection() {
    spy.clear();

    for (DigestAlgorithm algorithm :
        new DigestAlgorithm[] {DigestAlgorithm.SHA1, DigestAlgorithm.MD5}) {
      assertThatThrownBy(() ->
              spiedPort
                  .tspSource(PRODUCTION)
                  .getTimeStampResponse(algorithm, new byte[algorithm.getSaltLength()]))
          .isInstanceOf(TimestampRejectedException.class);
    }
    assertThat(spy.received()).isEmpty();
  }

  @Test
  void theResultIsACopyAndItsTextHasNoTokenNorDigest() {
    byte[] digest = digest("SHA-256", "cópia");
    TimestampResult result = port.timestamp(PRODUCTION, "SHA-256", digest);

    byte[] token = result.token();
    Arrays.fill(token, (byte) 0);
    assertThat(result.token()).isNotEqualTo(token);
    assertThat(result.toString())
        .doesNotContain(new BigInteger(1, digest).toString(16))
        .contains("production");
  }

  static byte[] digest(String algorithm, String text) {
    try {
      return MessageDigest.getInstance(algorithm)
          .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
