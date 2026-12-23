package io.github.okeimind.audit.verify;

import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import io.github.okeimind.shared.MutableClock;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponse;
import org.bouncycastle.tsp.TimeStampToken;

/**
 * Carimbos da {@code DevTsa} de teste com o relógio simulado: o {@code genTime} sai truncado no
 * segundo, como a TSA de teste devolve. A AC é gerada uma vez por JVM, em memória.
 */
public final class TestStamps {

  private static final Instant PKI_START = Instant.parse("2026-01-01T00:00:00Z");

  private static volatile TestPki pki;
  private static volatile TestPki foreignPki;

  private final MutableClock tsaClock;
  private final DevTsa tsa;

  private TestStamps(MutableClock tsaClock, TestPki current) {
    this.tsaClock = tsaClock;
    this.tsa = new DevTsa(current.tsa(), current.chainOf(current.tsa()), tsaClock);
  }

  /** TSA com o relógio próprio, posto pelo chamador antes de cada carimbo. */
  public static TestStamps create() {
    return new TestStamps(new MutableClock(PKI_START, ZoneOffset.UTC), pki());
  }

  /** TSA da AC dada, com o relógio próprio. */
  public static TestStamps of(TestPki current) {
    return new TestStamps(new MutableClock(PKI_START, ZoneOffset.UTC), current);
  }

  /** TSA de outra AC, com outra chave: a do atacante que monta a própria TSA. */
  public static TestStamps foreign() {
    TestPki current = foreignPki;
    if (current == null) {
      synchronized (TestStamps.class) {
        current = foreignPki;
        if (current == null) {
          current =
              TestPkiGenerator.generate(
                  new PkiOptions(
                      Clock.fixed(PKI_START, ZoneOffset.UTC), URI.create("http://localhost:9")));
          foreignPki = current;
        }
      }
    }
    return new TestStamps(new MutableClock(PKI_START, ZoneOffset.UTC), current);
  }

  private static TestPki pki() {
    TestPki current = pki;
    if (current == null) {
      synchronized (TestStamps.class) {
        current = pki;
        if (current == null) {
          current =
              TestPkiGenerator.generate(
                  new PkiOptions(
                      Clock.fixed(PKI_START, ZoneOffset.UTC), URI.create("http://localhost:9")));
          pki = current;
        }
      }
    }
    return current;
  }

  /** Carimbo dos 32 bytes do {@code checkpoint_hash}, com o relógio da TSA em {@code at}. */
  public byte[] stamp(String checkpointHash, Instant at) {
    tsaClock.set(at);
    return stampBytes(HexFormat.of().parseHex(checkpointHash));
  }

  /** Carimbo de bytes quaisquer. */
  public byte[] stampBytes(byte[] data) {
    try {
      TimeStampRequestGenerator generator = new TimeStampRequestGenerator();
      generator.setCertReq(true);
      TimeStampRequest request =
          generator.generate(TSPAlgorithms.SHA256, Merkle.sha256().digest(data));
      TimeStampResponse response = new TimeStampResponse(tsa.respond(request.getEncoded()));
      response.validate(request);
      return response.getTimeStampToken().getEncoded();
    } catch (Exception e) {
      throw new IllegalStateException("could not stamp", e);
    }
  }

  /** {@code genTime} do token. */
  public static Instant genTimeOf(byte[] token) {
    try {
      return new TimeStampToken(new org.bouncycastle.cms.CMSSignedData(token))
          .getTimeStampInfo()
          .getGenTime()
          .toInstant();
    } catch (Exception e) {
      throw new IllegalStateException("not a token", e);
    }
  }
}
