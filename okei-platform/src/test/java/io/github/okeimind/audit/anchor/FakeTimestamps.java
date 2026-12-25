package io.github.okeimind.audit.anchor;

import eu.europa.esig.dss.spi.x509.tsp.TSPSource;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.TimestampUnavailableException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponse;
import org.jspecify.annotations.Nullable;

/**
 * {@link TimestampPort} dos testes de unidade, sem rede: a {@code DevTsa} do {@code okei-devtools}
 * de cada ambiente responde em memória pelo relógio dado. Guarda os resumos pedidos e pode falhar
 * como TSA fora do ar ou como carimbo recusado.
 */
final class FakeTimestamps implements TimestampPort {

  enum Mode {
    NORMAL,
    UNAVAILABLE,
    INVALID
  }

  private final Map<TimestampEnvironment, DevTsa> tsas = new EnumMap<>(TimestampEnvironment.class);
  final List<byte[]> digests = new ArrayList<>();
  volatile Mode mode = Mode.NORMAL;
  private @Nullable Runnable duringNextStamp;

  FakeTimestamps(Clock clock) {
    AnchorTestPki pki = AnchorTestPki.get();
    tsas.put(TimestampEnvironment.PRODUCTION, devTsa(pki.production, clock));
    tsas.put(TimestampEnvironment.SANDBOX, devTsa(pki.sandbox, clock));
  }

  private static DevTsa devTsa(TestPki pki, Clock clock) {
    return new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock);
  }

  /** Roda uma vez, com o próximo pedido feito e ainda sem resposta. */
  synchronized void duringNextStamp(Runnable action) {
    duringNextStamp = action;
  }

  @Override
  public synchronized TimestampResult timestamp(
      TimestampEnvironment environment, String digestAlgorithm, byte[] digest) {
    Runnable meanwhile = duringNextStamp;
    duringNextStamp = null;
    if (meanwhile != null) {
      meanwhile.run();
    }
    digests.add(digest.clone());
    switch (mode) {
      case UNAVAILABLE ->
          throw new TimestampUnavailableException(
              environment, TimestampUnavailableException.Reason.CONNECTION_FAILED);
      case INVALID ->
          throw new InvalidTimestampException(
              environment, InvalidTimestampException.Reason.UNTRUSTED_TSA);
      case NORMAL -> {}
    }
    try {
      TimeStampRequestGenerator generator = new TimeStampRequestGenerator();
      generator.setCertReq(true);
      var request = generator.generate(TSPAlgorithms.SHA256, digest);
      TimeStampResponse response =
          new TimeStampResponse(tsas.get(environment).respond(request.getEncoded()));
      response.validate(request);
      var token = response.getTimeStampToken();
      return new TimestampResult(
          environment,
          token.getEncoded(),
          token.getTimeStampInfo().getGenTime().toInstant(),
          DevTsa.POLICY_OID,
          digestAlgorithm,
          digest);
    } catch (Exception e) {
      throw new IllegalStateException("could not stamp", e);
    }
  }

  @Override
  public TSPSource tspSource(TimestampEnvironment environment) {
    throw new UnsupportedOperationException();
  }
}
