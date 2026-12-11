package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.net.URI;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponse;
import org.bouncycastle.tsp.TimeStampToken;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Respostas da TSA de teste, sem HTTP. */
class DevTsaTest {

  private static final Instant NOW = Instant.parse("2026-12-11T13:15:30Z");

  private static TestPki pki;
  private MutableClock clock;
  private DevTsa tsa;

  @BeforeAll
  static void generate() {
    pki =
        TestPkiGenerator.generate(
            new PkiOptions(new MutableClock(NOW), URI.create("http://localhost:18319")));
  }

  @BeforeEach
  void newTsa() {
    clock = new MutableClock(NOW);
    tsa = new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock);
  }

  private static TimeStampRequest sha256Request(BigInteger nonce) throws Exception {
    TimeStampRequestGenerator generator = new TimeStampRequestGenerator();
    generator.setCertReq(true);
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(new byte[] {1, 2, 3});
    return generator.generate(TSPAlgorithms.SHA256, digest, nonce);
  }

  @Test
  void grantedResponseIsSignedByTheTsaCertificateAndEchoesTheRequest() throws Exception {
    TimeStampRequest request = sha256Request(BigInteger.valueOf(42));

    TimeStampResponse response = new TimeStampResponse(tsa.respond(request.getEncoded()));
    response.validate(request);
    TimeStampToken token = response.getTimeStampToken();

    assertThat(response.getStatus()).isEqualTo(PKIStatus.GRANTED);
    assertThat(token.getTimeStampInfo().getNonce()).isEqualTo(BigInteger.valueOf(42));
    assertThat(token.getTimeStampInfo().getPolicy().getId()).isEqualTo(DevTsa.POLICY_OID);
    assertThat(token.getSID().getSerialNumber())
        .isEqualTo(pki.tsa().certificate().getSerialNumber());
    assertThat(token.getCertificates().getMatches(null))
        .contains(new X509CertificateHolder(pki.tsa().certificate().getEncoded()));
  }

  @Test
  void generationTimeFollowsTheInjectedClock() throws Exception {
    TimeStampResponse first =
        new TimeStampResponse(tsa.respond(sha256Request(BigInteger.ONE).getEncoded()));
    clock.advance(Duration.ofMinutes(10));
    TimeStampResponse second =
        new TimeStampResponse(tsa.respond(sha256Request(BigInteger.TWO).getEncoded()));

    assertThat(first.getTimeStampToken().getTimeStampInfo().getGenTime()).isEqualTo(Date.from(NOW));
    assertThat(second.getTimeStampToken().getTimeStampInfo().getGenTime())
        .isEqualTo(Date.from(NOW.plus(Duration.ofMinutes(10))));
  }

  @Test
  void malformedRequestGetsARejection() throws Exception {
    TimeStampResponse response = new TimeStampResponse(tsa.respond(new byte[] {0x30, 0x03, 1}));

    assertThat(response.getStatus()).isEqualTo(PKIStatus.REJECTION);
    assertThat(response.getFailInfo().intValue()).isEqualTo(PKIFailureInfo.badDataFormat);
    assertThat(response.getTimeStampToken()).isNull();
  }

  @Test
  void sha1RequestGetsARejection() throws Exception {
    TimeStampRequest request =
        new TimeStampRequestGenerator()
            .generate(
                TSPAlgorithms.SHA1, MessageDigest.getInstance("SHA-1").digest(new byte[] {1}));

    TimeStampResponse response = new TimeStampResponse(tsa.respond(request.getEncoded()));

    assertThat(response.getStatus()).isEqualTo(PKIStatus.REJECTION);
    assertThat(response.getFailInfo().intValue()).isEqualTo(PKIFailureInfo.badAlg);
  }
}
