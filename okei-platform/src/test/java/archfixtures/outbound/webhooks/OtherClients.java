package archfixtures.outbound.webhooks;

import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import eu.europa.esig.dss.service.ocsp.OnlineOCSPSource;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.spi.client.http.NativeHTTPDataLoader;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.net.http.HttpClient;
import java.nio.channels.SocketChannel;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.net.ssl.SSLSocketFactory;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.springframework.core.io.UrlResource;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Client;

/** Iscas: uma classe por jeito de abrir uma saída fora do cliente único. */
public final class OtherClients {

  private OtherClients() {}

  /** Leitura de URL por referência de método. */
  @FunctionalInterface
  public interface Opener {
    InputStream open(URL url) throws IOException;
  }

  public static final class AsyncClient {
    public Object open() {
      return HttpAsyncClients.createDefault();
    }
  }

  public static final class JdkClient {
    public Object open() {
      return HttpClient.newHttpClient();
    }
  }

  public static final class Connection {
    public Object open(Object connection) {
      return ((HttpURLConnection) connection).getRequestMethod();
    }
  }

  public static final class UrlOpen {
    public Object open(URL url) throws IOException {
      URLConnection connection = url.openConnection();
      return connection;
    }
  }

  public static final class UrlStream {
    public Object open() {
      Opener opener = URL::openStream;
      return opener;
    }
  }

  public static final class SpringRestClient {
    public Object open() {
      return RestClient.create();
    }
  }

  public static final class SpringRestTemplate {
    public Object open() {
      return new RestTemplate();
    }
  }

  public static final class PlainSocket {
    public Object open(String host) throws IOException {
      return new Socket(host, 443);
    }
  }

  public static final class Channel {
    public Object open() throws IOException {
      return SocketChannel.open();
    }
  }

  public static final class TlsSocket {
    public Object open(String host) throws IOException {
      return SSLSocketFactory.getDefault().createSocket(host, 443);
    }
  }

  public static final class DssLoader {
    public Object open() {
      return new CommonsDataLoader();
    }
  }

  public static final class SdkClient {
    public Object open() {
      return S3Client.builder().build();
    }
  }

  public static final class SdkCrtBuilder {
    public Object open() {
      return S3AsyncClient.crtBuilder().build();
    }
  }

  public static final class SdkCrtClient {
    public Object open() {
      return S3AsyncClient.crtCreate();
    }
  }

  public static final class SpringUrlResource {
    public Object open(String url) throws IOException {
      return new UrlResource(url).getInputStream();
    }
  }

  public static final class DssNativeLoader {
    public Object open(String url) {
      return new NativeHTTPDataLoader().get(url);
    }
  }

  public static final class DssAia {
    public Object open() {
      return new DefaultAIASource();
    }
  }

  public static final class DssAiaReference {
    public Object open() {
      Supplier<Object> source = DefaultAIASource::new;
      return source.get();
    }
  }

  public static final class DssOcsp {
    public Object open() {
      return new OnlineOCSPSource();
    }
  }

  public static final class DssCrl {
    public Object open() {
      return new OnlineCRLSource();
    }
  }

  public static final class DssTsp {
    public Object open(String url) {
      return new OnlineTSPSource(url);
    }
  }

  public static final class DssTspWithoutUrl {
    public Object open() {
      return new OnlineTSPSource();
    }
  }

  public static final class DssVerifier {
    public Object open() {
      return new CommonCertificateVerifier();
    }
  }

  /** O construtor da classe mãe é chamado sem aparecer no fonte. */
  public static final class DssVerifierSubclass extends CommonCertificateVerifier {}

  public static final class DssVerifierFalse {
    public Object open() {
      return new CommonCertificateVerifier(false);
    }
  }

  public static final class DssVerifierUnknownFlag {
    public Object open(boolean offline) {
      return new CommonCertificateVerifier(offline);
    }
  }

  /** No bytecode, a última instrução antes da chamada é o {@code true}. */
  public static final class DssVerifierSometimesTrue {
    public Object open(boolean known, boolean offline) {
      return new CommonCertificateVerifier(known ? offline : true);
    }
  }

  public static final class DssVerifierReference {
    public Object open(boolean offline) {
      Function<Boolean, Object> verifier = CommonCertificateVerifier::new;
      return verifier.apply(offline);
    }
  }
}
