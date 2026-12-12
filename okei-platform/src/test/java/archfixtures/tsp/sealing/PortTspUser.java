package archfixtures.tsp.sealing;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;

/** Cumpre a regra: usa o TSPSource que recebe, sem criar nem implementar um. */
public class PortTspUser {
  private final TSPSource source;

  public PortTspUser(TSPSource source) {
    this.source = source;
  }

  public TimestampBinary stamp(byte[] digest) {
    return source.getTimeStampResponse(DigestAlgorithm.SHA256, digest);
  }
}
