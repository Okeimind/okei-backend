package archfixtures.outbound.webhooks;

import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.ocsp.OnlineOCSPSource;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.spi.client.http.DataLoader;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource;
import java.util.List;
import java.util.function.Supplier;

/** Controle: o DSS sem rede própria, com o verificador sem fontes ou com o carregador recebido. */
public final class OfflineDss {

  public Object verifier() {
    CommonCertificateVerifier verifier = new CommonCertificateVerifier(true);
    verifier.setAIASource(null);
    verifier.setOcspSource(null);
    verifier.setCrlSource(null);
    return verifier;
  }

  public Object verifierInALambda() {
    Supplier<Object> verifier = () -> new CommonCertificateVerifier(true);
    return verifier.get();
  }

  public Object sourcesWithTheGivenLoader(String url, DataLoader loader) {
    return List.of(
        new DefaultAIASource(loader),
        new OnlineOCSPSource(loader),
        new OnlineCRLSource(loader),
        new OnlineTSPSource(url, loader));
  }
}
