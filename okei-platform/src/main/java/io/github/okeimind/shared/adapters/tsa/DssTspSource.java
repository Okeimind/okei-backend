package io.github.okeimind.shared.adapters.tsa;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.TimestampResult;
import org.jspecify.annotations.Nullable;

/**
 * {@link TSPSource} do DSS para o selo PAdES. Delega à {@link TimestampPort}: o mesmo pedido, as
 * mesmas conferências, as mesmas exceções e a mesma métrica. Algoritmo fora de SHA-256, SHA-384 e
 * SHA-512 é recusado pela porta antes de abrir conexão.
 */
final class DssTspSource implements TSPSource {

  private static final long serialVersionUID = 1L;

  private final transient TimestampPort port;
  private final TimestampEnvironment environment;

  DssTspSource(TimestampPort port, TimestampEnvironment environment) {
    this.port = port;
    this.environment = environment;
  }

  @Override
  public TimestampBinary getTimeStampResponse(
      @Nullable DigestAlgorithm digestAlgorithm, byte[] digest) {
    String name = digestAlgorithm == null ? "" : digestAlgorithm.getJavaName();
    TimestampResult result = port.timestamp(environment, name, digest);
    return new TimestampBinary(result.token());
  }
}
