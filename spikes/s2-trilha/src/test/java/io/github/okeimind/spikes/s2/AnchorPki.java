package io.github.okeimind.spikes.s2;

import io.github.okeimind.devtools.CrlPublisher;
import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import io.github.okeimind.spikes.s2.anchor.RootStamper;
import io.github.okeimind.spikes.s2.anchor.TspRootStamper;
import io.github.okeimind.spikes.s2.verify.DssRootTimestampValidator;
import java.io.IOException;
import java.time.Clock;
import java.util.List;

/**
 * AC de teste do okei-devtools com a LCR e a TSA servidas em portas livres do loopback. A TSA e a
 * LCR usam o relógio dado. Nenhuma chave é gravada em disco.
 */
public final class AnchorPki implements AutoCloseable {

  public final TestPki pki;
  private final DevPkiHttpServer crlServer;
  private final DevPkiHttpServer tsaServer;

  private AnchorPki(TestPki pki, DevPkiHttpServer crlServer, DevPkiHttpServer tsaServer) {
    this.pki = pki;
    this.crlServer = crlServer;
    this.tsaServer = tsaServer;
  }

  public static AnchorPki start(Clock clock) throws IOException {
    DevPkiHttpServer crlServer = DevPkiHttpServer.bind(0);
    try {
      TestPki pki = TestPkiGenerator.generate(new PkiOptions(clock, crlServer.baseUri()));
      crlServer.startCrls(new CrlPublisher(pki, clock));
      DevPkiHttpServer tsaServer =
          DevPkiHttpServer.startTsa(0, new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock));
      return new AnchorPki(pki, crlServer, tsaServer);
    } catch (IOException | RuntimeException e) {
      crlServer.close();
      throw e;
    }
  }

  /** Carimbo pela TSA desta AC, pelo {@code OnlineTSPSource}. */
  public RootStamper stamper() {
    return new TspRootStamper(tsaServer.tsaUri().toString());
  }

  /** Validação com o TrustStore só com a raiz desta AC e a intermediária como auxiliar. */
  public DssRootTimestampValidator validator(Clock clock) {
    return new DssRootTimestampValidator(
        List.of(pki.root().certificate()), List.of(pki.intermediate().certificate()), clock);
  }

  @Override
  public void close() {
    tsaServer.close();
    crlServer.close();
  }
}
