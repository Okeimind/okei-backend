package archfixtures.tsp.shared.adapters.tsa;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;

/** Cumpre a regra: o adaptador cria o OnlineTSPSource e implementa o TSPSource. */
public class AdapterTspSource implements TSPSource {
  private static final long serialVersionUID = 1L;

  @Override
  public TimestampBinary getTimeStampResponse(DigestAlgorithm digestAlgorithm, byte[] digest) {
    return new OnlineTSPSource("https://tsa.example.com/tsa")
        .getTimeStampResponse(digestAlgorithm, digest);
  }
}
