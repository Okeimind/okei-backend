package archfixtures.outbound.webhooks;

import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.net.http.HttpClient;
import java.nio.channels.SocketChannel;
import javax.net.ssl.SSLSocketFactory;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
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
}
