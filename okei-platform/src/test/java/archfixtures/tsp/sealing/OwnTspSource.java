package archfixtures.tsp.sealing;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;

/** Isca: implementa o TSPSource do DSS fora do adaptador. */
public class OwnTspSource implements TSPSource {
  private static final long serialVersionUID = 1L;

  @Override
  public TimestampBinary getTimeStampResponse(DigestAlgorithm digestAlgorithm, byte[] digest) {
    return new TimestampBinary(digest);
  }
}
