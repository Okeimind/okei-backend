package io.github.okeimind.shared.outbound;

import io.github.okeimind.shared.outbound.OutboundException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.MessageConstraintException;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.config.RegistryBuilder;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.reactor.ssl.SSLBufferMode;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * O cliente HTTP de saída da plataforma, sobre o Apache HttpClient 5 clássico, em HTTP/1.1. Seguro
 * para uso concorrente.
 *
 * <p>Regras de toda tentativa:
 *
 * <ul>
 *   <li>o nome é resolvido a cada conexão nova, a {@link OutboundGuard} confere todos os endereços
 *       da resposta e a conexão usa exatamente esses endereços; a porta é conferida no mesmo ponto;
 *   <li>o TLS, 1.2 ou mais novo, confere o nome do host da URL;
 *   <li>redirecionamento é falha, e o {@code Location} não é lido;
 *   <li>o prazo total cobre a consulta de DNS, a conexão, o TLS, o envio e a leitura, mesmo que o
 *       destino mande um byte de cada vez;
 *   <li>o corpo é lido só até o teto, sem descompressão, e a conexão com resto por ler é fechada;
 *   <li>sem proxy do sistema nem das propriedades da JVM, sem cookie e sem nova tentativa.
 * </ul>
 *
 * <p>Toda falha sai como {@link OutboundException}, sem causa, e entra na métrica. Nada do destino
 * vai para log. Depois do {@link #close}, toda chamada falha do mesmo jeito.
 */
public final class OutboundHttp implements AutoCloseable {

  static final String USER_AGENT = "Okeimind/1.0";

  private static final Logger LOG = LoggerFactory.getLogger(OutboundHttp.class);

  /** Conexões por destino: cobre as chamadas simultâneas de uma instância sem fila no pool. */
  private static final int MAX_CONNECTIONS = 64;

  /** Consultas de DNS simultâneas; as que excedem esperam dentro do próprio prazo. */
  private static final int MAX_LOOKUPS = 32;

  /** A tentativa em curso na thread, lida pelo resolvedor. Sem ela, nenhuma conexão abre. */
  private static final ScopedValue<Attempt> ATTEMPT = ScopedValue.newInstance();

  private record Attempt(long deadline, boolean plaintext) {}

  @FunctionalInterface
  private interface Reader<T> {
    T read(HttpPost request, ClassicHttpResponse response) throws IOException;
  }

  private final OutboundUse use;
  private final OutboundLimits limits;
  private final int maxHeaderBytes;
  private final OutboundMetrics metrics;
  private final CloseableHttpClient client;
  private final ScheduledThreadPoolExecutor deadlines;
  private final ThreadPoolExecutor lookups;

  OutboundHttp(
      OutboundUse use,
      OutboundGuard guard,
      OutboundLimits limits,
      int maxHeaderBytes,
      int maxHeaders,
      SSLContext tls,
      OutboundMetrics metrics) {
    this.use = use;
    this.limits = limits;
    this.maxHeaderBytes = maxHeaderBytes;
    this.metrics = metrics;
    this.deadlines =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("outbound-deadline-" + use.value()).factory());
    this.deadlines.setRemoveOnCancelPolicy(true);
    // A consulta de DNS do sistema não se interrompe. Ela roda fora da thread da tentativa, que
    // assim volta no prazo mesmo com o DNS travado.
    this.lookups =
        new ThreadPoolExecutor(
            MAX_LOOKUPS,
            MAX_LOOKUPS,
            10,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            Thread.ofPlatform().daemon().name("outbound-dns-" + use.value() + "-", 0).factory());
    this.lookups.allowCoreThreadTimeOut(true);
    this.client = client(limits, maxHeaderBytes, maxHeaders, tls, new GuardedDnsResolver(guard));
  }

  private static CloseableHttpClient client(
      OutboundLimits limits,
      int maxHeaderBytes,
      int maxHeaders,
      SSLContext tls,
      DnsResolver resolver) {
    TlsSocketStrategy tlsStrategy =
        new DefaultClientTlsStrategy(
            tls,
            new String[] {"TLSv1.3", "TLSv1.2"},
            null,
            SSLBufferMode.STATIC,
            HostnameVerificationPolicy.BOTH,
            HttpsSupport.getDefaultHostnameVerifier());
    return HttpClients.custom()
        .setConnectionManager(
            new DirectConnections()
                .setDnsResolver(resolver)
                .setTlsSocketStrategy(tlsStrategy)
                .setConnectionFactory(
                    ManagedHttpClientConnectionFactory.builder()
                        .http1Config(
                            Http1Config.custom()
                                .setMaxLineLength(maxHeaderBytes)
                                // O HttpCore recusa ao chegar a este número.
                                .setMaxHeaderCount(maxHeaders + 1)
                                .build())
                        .build())
                .setDefaultConnectionConfig(
                    ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(limits.connect()))
                        .setSocketTimeout(Timeout.of(limits.read()))
                        .build())
                .setMaxConnPerRoute(MAX_CONNECTIONS)
                .setMaxConnTotal(MAX_CONNECTIONS * 2)
                .build())
        .setDefaultRequestConfig(
            RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.of(limits.connect()))
                .setResponseTimeout(Timeout.of(limits.read()))
                .setProtocolUpgradeEnabled(false)
                .build())
        .setUserAgent(USER_AGENT)
        .disableRedirectHandling()
        .disableAutomaticRetries()
        .disableCookieManagement()
        .disableAuthCaching()
        .disableContentCompression()
        .build();
  }

  /**
   * Envia o pedido e devolve só o código de status. O corpo da resposta é lido até o teto e
   * descartado.
   *
   * @throws OutboundException se a tentativa falha ou a resposta é um redirecionamento
   */
  public int send(OutboundPost post) {
    return attempt(
        post,
        (request, response) -> {
          discard(request, response.getEntity());
          return response.getCode();
        });
  }

  /**
   * Envia o pedido e devolve a resposta. O corpo só é lido no 2xx, e acima do teto a tentativa
   * falha.
   *
   * @throws OutboundException se a tentativa falha ou a resposta é um redirecionamento
   */
  public OutboundReply exchange(OutboundPost post) {
    return attempt(
        post,
        (request, response) -> {
          int status = response.getCode();
          Header retryAfter = response.getFirstHeader("Retry-After");
          byte[] body = new byte[0];
          if (status >= 200 && status < 300) {
            body = whole(response.getEntity());
          } else {
            request.cancel();
          }
          return new OutboundReply(status, body, retryAfter == null ? null : retryAfter.getValue());
        });
  }

  private <T> T attempt(OutboundPost post, Reader<T> reader) {
    HttpPost request = new HttpPost(post.url().toUri());
    post.headers().forEach(request::setHeader);
    request.setEntity(new ByteArrayEntity(post.body(), ContentType.create(post.contentType())));

    AtomicBoolean expired = new AtomicBoolean();
    long deadline = System.nanoTime() + limits.attempt().toNanos();
    ScheduledFuture<?> timer;
    try {
      timer =
          deadlines.schedule(
              () -> {
                expired.set(true);
                request.cancel();
              },
              limits.attempt().toNanos(),
              TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      // O cliente já foi fechado.
      throw failed(OutboundException.of(Reason.CONNECT));
    }
    try {
      return ScopedValue.where(ATTEMPT, new Attempt(deadline, !post.url().https()))
          .call(() -> perform(request, reader));
    } catch (OutboundException e) {
      throw failed(e);
    } catch (IOException | RuntimeException e) {
      // O prazo pode vencer na thread da tentativa um pouco antes de o agendador marcar.
      boolean late = expired.get() || deadline - System.nanoTime() <= 0;
      throw failed(late ? OutboundException.of(Reason.TIMEOUT) : classify(e));
    } finally {
      timer.cancel(false);
    }
  }

  private <T> T perform(HttpPost request, Reader<T> reader) throws IOException {
    ClassicHttpResponse response = client.executeOpen(null, request, null);
    boolean read = false;
    try {
      int status = response.getCode();
      if (status >= 300 && status < 400) {
        throw OutboundException.redirect(status);
      }
      int headerBytes = 0;
      for (Header header : response.getHeaders()) {
        String value = header.getValue();
        headerBytes += header.getName().length() + (value == null ? 0 : value.length());
      }
      if (headerBytes > maxHeaderBytes) {
        throw OutboundException.of(Reason.RESPONSE_TOO_LARGE);
      }
      T result = reader.read(request, response);
      read = true;
      return result;
    } finally {
      if (!read) {
        // Fecha a conexão sem ler o resto.
        request.cancel();
      }
      try {
        response.close();
      } catch (IOException | RuntimeException e) {
        // A resposta já foi lida ou recusada; a conexão não volta ao pool.
      }
    }
  }

  /** Lê e descarta até o teto. Com resto por ler, fecha a conexão em vez de reaproveitá-la. */
  private void discard(HttpPost request, HttpEntity entity) throws IOException {
    if (entity == null) {
      return;
    }
    byte[] buffer = new byte[8192];
    int total = 0;
    InputStream in = entity.getContent();
    while (total < limits.maxBody()) {
      int read = in.read(buffer, 0, Math.min(buffer.length, limits.maxBody() - total));
      if (read < 0) {
        return;
      }
      total += read;
    }
    request.cancel();
  }

  private byte[] whole(HttpEntity entity) throws IOException {
    if (entity == null) {
      return new byte[0];
    }
    if (entity.getContentLength() > limits.maxBody()) {
      throw OutboundException.of(Reason.RESPONSE_TOO_LARGE);
    }
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    InputStream in = entity.getContent();
    int read;
    while ((read = in.read(buffer)) >= 0) {
      if (body.size() + read > limits.maxBody()) {
        throw OutboundException.of(Reason.RESPONSE_TOO_LARGE);
      }
      body.write(buffer, 0, read);
    }
    return body.toByteArray();
  }

  private OutboundException failed(OutboundException failure) {
    metrics.failure(use, failure.reason());
    LOG.warn("outbound attempt failed client={} reason={}", use.value(), failure.reason().value());
    return failure;
  }

  private static OutboundException classify(Exception failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      switch (cause) {
        case BlockedAddressException e -> {
          return OutboundException.of(Reason.BLOCKED_ADDRESS);
        }
        case BlockedPortException e -> {
          return OutboundException.of(Reason.PORT);
        }
        case LookupTimeoutException e -> {
          return OutboundException.of(Reason.TIMEOUT);
        }
        case ConnectTimeoutException e -> {
          return OutboundException.connectTimeout();
        }
        case SocketTimeoutException e -> {
          return OutboundException.of(Reason.TIMEOUT);
        }
        case MessageConstraintException e -> {
          return OutboundException.of(Reason.RESPONSE_TOO_LARGE);
        }
        case SSLException e -> {
          return OutboundException.of(Reason.TLS);
        }
        default -> {
          // segue para a causa
        }
      }
    }
    return OutboundException.of(Reason.CONNECT);
  }

  @Override
  public void close() {
    deadlines.shutdownNow();
    lookups.shutdownNow();
    try {
      client.close();
    } catch (IOException e) {
      // nada a fazer no encerramento
    }
  }

  /** O DNS não respondeu dentro do prazo da tentativa. */
  private static final class LookupTimeoutException extends UnknownHostException {
    private static final long serialVersionUID = 1L;

    LookupTimeoutException() {
      super("name lookup timed out");
    }
  }

  /**
   * Resolvedor do HttpClient, chamado por ele a cada conexão nova. A lista devolvida é a que o
   * cliente usa para conectar.
   */
  private final class GuardedDnsResolver implements DnsResolver {

    private final OutboundGuard guard;

    GuardedDnsResolver(OutboundGuard guard) {
      this.guard = guard;
    }

    @Override
    public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
      if (!ATTEMPT.isBound()) {
        throw new BlockedAddressException();
      }
      Attempt attempt = ATTEMPT.get();
      Future<List<InetAddress>> lookup =
          lookups.submit(() -> guard.approve(host, port, attempt.plaintext()));
      try {
        long left = attempt.deadline() - System.nanoTime();
        return lookup.get(left, TimeUnit.NANOSECONDS).stream()
            .map(address -> new InetSocketAddress(address, port))
            .toList();
      } catch (TimeoutException e) {
        throw new LookupTimeoutException();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new LookupTimeoutException();
      } catch (ExecutionException e) {
        if (e.getCause() instanceof UnknownHostException refused) {
          throw refused;
        }
        throw new UnknownHostException("name lookup failed");
      } finally {
        lookup.cancel(true);
      }
    }

    /** Sem a porta não há como conferir a conexão; o cliente usa sempre a forma com porta. */
    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
      throw new BlockedPortException();
    }

    /** O nome da URL é o que vale para o TLS; nenhuma consulta reversa. */
    @Override
    public String resolveCanonicalHostname(String host) {
      return host;
    }
  }

  /**
   * Conexões sempre diretas. O soquete padrão do JDK segue o proxy SOCKS das propriedades da JVM, e
   * a conexão iria ao proxy em vez do endereço aprovado. Depois do prazo, nenhum soquete novo abre,
   * mesmo que o nome tenha outros endereços por tentar.
   */
  private static final class DirectConnections extends PoolingHttpClientConnectionManagerBuilder {

    @Override
    protected HttpClientConnectionOperator createConnectionOperator(
        SchemePortResolver schemePortResolver,
        DnsResolver dnsResolver,
        TlsSocketStrategy tlsSocketStrategy) {
      return new DefaultHttpClientConnectionOperator(
          proxy -> directSocket(),
          schemePortResolver,
          dnsResolver,
          RegistryBuilder.<TlsSocketStrategy>create().register("https", tlsSocketStrategy).build());
    }

    private static Socket directSocket() throws SocketException {
      if (!ATTEMPT.isBound() || ATTEMPT.get().deadline() - System.nanoTime() <= 0) {
        throw new SocketException("attempt deadline reached");
      }
      return new Socket(Proxy.NO_PROXY);
    }
  }
}
