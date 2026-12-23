package io.github.okeimind.shared.adapters.tsa;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.service.NonceSource;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.spi.client.http.DataLoader;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;
import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.TimestampCalledInTransactionException;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampException;
import io.github.okeimind.shared.TimestampNotConfiguredException;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.adapters.tsa.TimestampResponseVerifier.Expected;
import io.github.okeimind.shared.adapters.tsa.TimestampResponseVerifier.SkewHolder;
import io.github.okeimind.shared.adapters.tsa.TimestampResponseVerifier.Verified;
import io.github.okeimind.shared.adapters.tsa.TsaMetrics.Outcome;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.net.InetAddress;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.TrustAnchor;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link TimestampPort} sobre a TSA RFC 3161.
 *
 * <p>Cada chamada cria o próprio {@link OnlineTSPSource}, com o nonce da chamada (128 bits do
 * {@link SecureRandom}, o bit mais alto ligado) e um {@link DataLoader} que guarda a resposta crua.
 * O {@code OnlineTSPSource} monta o pedido com {@code certReq} e também confere nonce e resumo pelo
 * Bouncy Castle; a porta não confia nisso e confere a resposta crua por conta própria ({@link
 * TimestampResponseVerifier}). Se o DSS recusar uma resposta que passou na conferência da porta, o
 * carimbo é recusado com {@code invalid_signature}. Nenhuma instância é compartilhada entre
 * chamadas, além do cliente HTTP e do verificador, que não têm estado.
 */
public final class TsaTimestampAdapter implements TimestampPort, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(TsaTimestampAdapter.class);

  private static final Map<String, Algorithm> ALGORITHMS =
      Map.of(
          "SHA-256", new Algorithm(NISTObjectIdentifiers.id_sha256, 32),
          "SHA-384", new Algorithm(NISTObjectIdentifiers.id_sha384, 48),
          "SHA-512", new Algorithm(NISTObjectIdentifiers.id_sha512, 64));

  private final Map<TimestampEnvironment, TsaEndpoint> endpoints;
  private final TsaHttpClient http;
  private final TimestampResponseVerifier verifier;
  private final TsaMetrics metrics;
  private final SecureRandom random = new SecureRandom();

  TsaTimestampAdapter(
      Map<TimestampEnvironment, TsaEndpoint> endpoints,
      TsaHttpClient http,
      TimestampResponseVerifier verifier,
      TsaMetrics metrics) {
    this.endpoints =
        endpoints.isEmpty()
            ? Map.of()
            : new EnumMap<>(Objects.requireNonNull(endpoints, "endpoints"));
    this.http = http;
    this.verifier = verifier;
    this.metrics = metrics;
  }

  /**
   * Cria a porta a partir da configuração, com o contexto TLS padrão do JDK e a resolução de nomes
   * do sistema.
   *
   * @param localOrTest se a aplicação está no modo local ({@link
   *     io.github.okeimind.shared.LocalEnvironmentGuard#isLocalMode}): perfil {@code local} ou
   *     {@code test} ativo e, junto, {@code okei.environment} {@code local} ou {@code test}
   * @throws IllegalStateException se a configuração não vale; fora do modo local, também sem nenhum
   *     ambiente configurado
   */
  public static TsaTimestampAdapter create(
      TsaProperties properties, Clock clock, MeterRegistry registry, boolean localOrTest) {
    SSLContext tls;
    try {
      tls = SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Default TLS context unavailable", e);
    }
    return create(properties, clock, registry, localOrTest, tls, TsaEndpoint.Resolver.system());
  }

  static TsaTimestampAdapter create(
      TsaProperties properties,
      Clock clock,
      MeterRegistry registry,
      boolean localOrTest,
      SSLContext tls,
      TsaEndpoint.Resolver resolver) {
    return create(
        properties,
        clock,
        registry,
        localOrTest,
        tls,
        resolver,
        GuardedDnsResolver.policy(localOrTest));
  }

  /**
   * Como o anterior, com a política de endereços aprovados na conexão dada pelo chamador (os testes
   * usam endereços de loopback como se fossem públicos).
   */
  static TsaTimestampAdapter create(
      TsaProperties properties,
      Clock clock,
      MeterRegistry registry,
      boolean localOrTest,
      SSLContext tls,
      TsaEndpoint.Resolver resolver,
      Predicate<InetAddress> approvedAddress) {
    Map<TimestampEnvironment, TsaEndpoint> endpoints = new EnumMap<>(TimestampEnvironment.class);
    TsaProperties.Endpoint production = properties.production();
    TsaProperties.Endpoint sandbox = properties.sandbox();
    put(
        endpoints,
        TsaEndpoint.read(TimestampEnvironment.PRODUCTION, production, localOrTest, resolver));
    put(endpoints, TsaEndpoint.read(TimestampEnvironment.SANDBOX, sandbox, localOrTest, resolver));
    if (endpoints.isEmpty() && !localOrTest) {
      throw new IllegalStateException(
          "okei.tsa: configure okei.tsa.production or okei.tsa.sandbox for the worker and seal"
              + " profiles");
    }
    TsaHttpClient http =
        new TsaHttpClient(
            tls,
            properties.connectTimeout(),
            properties.readTimeout(),
            (int) properties.maxResponseSize().toBytes(),
            properties.maxRetryAfter(),
            clock,
            new GuardedDnsResolver(resolver, approvedAddress));
    return new TsaTimestampAdapter(
        endpoints,
        http,
        new TimestampResponseVerifier(clock, properties.maxSkew()),
        new TsaMetrics(registry));
  }

  private static void put(
      Map<TimestampEnvironment, TsaEndpoint> endpoints, @Nullable TsaEndpoint endpoint) {
    if (endpoint != null) {
      endpoints.put(endpoint.environment(), endpoint);
    }
  }

  @Override
  public TimestampResult timestamp(
      TimestampEnvironment environment, String digestAlgorithm, byte[] digest) {
    Objects.requireNonNull(environment, "environment");
    long started = System.nanoTime();
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      LOG.error("tsa called inside a database transaction environment={}", environment.value());
      throw new TimestampCalledInTransactionException(environment);
    }
    SkewHolder skew = new SkewHolder();
    try {
      TimestampResult result = request(environment, digestAlgorithm, digest, skew);
      finish(environment, Outcome.OK, "none", skew, started);
      return result;
    } catch (TimestampException e) {
      finish(environment, outcomeOf(e), e.reason(), skew, started);
      throw e;
    } catch (RuntimeException e) {
      // Nada além de TimestampException sai da porta. A causa não é anexada: a mensagem pode
      // trazer texto da TSA.
      TimestampUnavailableException unavailable =
          new TimestampUnavailableException(
              environment, TimestampUnavailableException.Reason.MALFORMED_RESPONSE);
      LOG.warn(
          "tsa unexpected failure environment={} error={}",
          environment.value(),
          e.getClass().getName());
      finish(environment, Outcome.UNAVAILABLE, unavailable.reason(), skew, started);
      throw unavailable;
    }
  }

  private TimestampResult request(
      TimestampEnvironment environment, String digestAlgorithm, byte[] digest, SkewHolder skew) {
    TsaEndpoint endpoint = endpoints.get(environment);
    if (endpoint == null) {
      throw new TimestampNotConfiguredException(environment);
    }
    Algorithm algorithm = digestAlgorithm == null ? null : ALGORITHMS.get(digestAlgorithm);
    if (algorithm == null) {
      throw new TimestampRejectedException(
          environment, TimestampRejectedException.Reason.UNSUPPORTED_DIGEST_ALGORITHM);
    }
    if (digest == null || digest.length != algorithm.length()) {
      throw new TimestampRejectedException(
          environment, TimestampRejectedException.Reason.INVALID_DIGEST);
    }
    byte[] requested = digest.clone();
    BigInteger nonce = new BigInteger(127, random).setBit(127);

    ResponseCapture capture = new ResponseCapture(http, endpoint);
    OnlineTSPSource source = new OnlineTSPSource(endpoint.url().toString(), capture);
    source.setNonceSource(new CallNonce(nonce));
    boolean acceptedByDss;
    try {
      source.getTimeStampResponse(DigestAlgorithm.forOID(algorithm.oid().getId()), requested);
      acceptedByDss = true;
    } catch (TimestampException e) {
      throw e;
    } catch (RuntimeException e) {
      // O DSS recusou a resposta (ou falhou ao lê-la); a conferência da porta diz o motivo.
      acceptedByDss = false;
    }
    byte[] response = capture.response();
    if (response == null) {
      throw new TimestampUnavailableException(
          environment, TimestampUnavailableException.Reason.CONNECTION_FAILED);
    }
    Verified verified =
        verifier.verify(response, new Expected(endpoint, algorithm.oid(), requested, nonce), skew);
    if (!acceptedByDss) {
      throw new InvalidTimestampException(
          environment, InvalidTimestampException.Reason.INVALID_SIGNATURE);
    }
    return new TimestampResult(
        environment,
        verified.encoded(),
        verified.genTime(),
        verified.token().getTimeStampInfo().getPolicy().getId(),
        digestAlgorithm,
        requested);
  }

  private void finish(
      TimestampEnvironment environment,
      Outcome outcome,
      String reason,
      SkewHolder skew,
      long started) {
    long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
    metrics.request(environment, outcome, reason);
    Duration measured = skew.skew;
    if (measured != null) {
      metrics.skew(environment, outcome, measured);
    }
    switch (outcome) {
      case OK ->
          LOG.info(
              "tsa timestamp environment={} outcome={} duration_ms={}",
              environment.value(),
              outcome.value(),
              elapsedMillis);
      case INVALID ->
          LOG.error(
              "tsa timestamp refused environment={} outcome={} reason={} duration_ms={}",
              environment.value(),
              outcome.value(),
              reason,
              elapsedMillis);
      default ->
          LOG.warn(
              "tsa timestamp failed environment={} outcome={} reason={} duration_ms={}",
              environment.value(),
              outcome.value(),
              reason,
              elapsedMillis);
    }
  }

  private static Outcome outcomeOf(TimestampException failure) {
    return switch (failure) {
      case TimestampUnavailableException e -> Outcome.UNAVAILABLE;
      case TimestampRejectedException e -> Outcome.REJECTED;
      case InvalidTimestampException e -> Outcome.INVALID;
      case TimestampNotConfiguredException e -> Outcome.NOT_CONFIGURED;
      case TimestampCalledInTransactionException e -> Outcome.REJECTED;
    };
  }

  @Override
  public TSPSource tspSource(TimestampEnvironment environment) {
    return new DssTspSource(this, Objects.requireNonNull(environment, "environment"));
  }

  /** Âncoras de confiança de cada ambiente configurado, para a conferência do token guardado. */
  Map<TimestampEnvironment, Set<TrustAnchor>> trustAnchors() {
    Map<TimestampEnvironment, Set<TrustAnchor>> anchors = new EnumMap<>(TimestampEnvironment.class);
    endpoints.forEach((environment, endpoint) -> anchors.put(environment, endpoint.trustAnchors()));
    return anchors;
  }

  /** Ambientes com TSA configurada. */
  List<TimestampEnvironment> configuredEnvironments() {
    return List.copyOf(endpoints.keySet());
  }

  @Override
  public void close() {
    http.close();
  }

  private record Algorithm(ASN1ObjectIdentifier oid, int length) {}

  /** Nonce fixo de uma chamada. */
  private record CallNonce(BigInteger nonce) implements NonceSource {
    private static final long serialVersionUID = 1L;

    @Override
    public byte[] getNonceValue() {
      return nonce.toByteArray();
    }
  }

  /**
   * {@link DataLoader} de uma chamada: manda o pedido pelo cliente HTTP da porta, só para a URL do
   * ambiente, e guarda a resposta crua para a conferência.
   */
  @SuppressWarnings("serial")
  private static final class ResponseCapture implements DataLoader {

    private final transient TsaHttpClient http;
    private final transient TsaEndpoint endpoint;
    private transient byte @Nullable [] response;

    ResponseCapture(TsaHttpClient http, TsaEndpoint endpoint) {
      this.http = http;
      this.endpoint = endpoint;
    }

    byte @Nullable [] response() {
      return response;
    }

    @Override
    public byte[] post(String url, byte[] content) {
      // O OnlineTSPSource recebe a URL do ambiente; o pedido nunca vai a outra.
      byte[] body = http.post(endpoint, content);
      response = body;
      return body.clone();
    }

    @Override
    public byte[] get(String url) {
      throw new UnsupportedOperationException("the TSA client only posts");
    }

    @Override
    public DataAndUrl get(List<String> urlStrings) {
      throw new UnsupportedOperationException("the TSA client only posts");
    }

    @Override
    public void setContentType(String contentType) {
      // O tipo é sempre application/timestamp-query.
    }
  }
}
