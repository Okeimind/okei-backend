package archfixtures.tsp.sealing;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.model.TimestampBinary;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;

/** Isca: pede o carimbo direto ao DSS, sem passar pela conferência da porta. */
public class DirectTspCaller {
  public TimestampBinary stamp(byte[] digest) {
    return new OnlineTSPSource("https://tsa.example.com/tsa")
        .getTimeStampResponse(DigestAlgorithm.SHA256, digest);
  }
}
