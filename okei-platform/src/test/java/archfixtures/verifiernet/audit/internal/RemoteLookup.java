package archfixtures.verifiernet.audit.internal;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;

/** Segundo salto da isca: abre cliente HTTP. */
public class RemoteLookup {

  public Object fetch(String url) throws Exception {
    try (HttpClient client = HttpClient.newHttpClient()) {
      return client.send(
          HttpRequest.newBuilder(URI.create(url)).build(),
          java.net.http.HttpResponse.BodyHandlers.discarding());
    }
  }
}
