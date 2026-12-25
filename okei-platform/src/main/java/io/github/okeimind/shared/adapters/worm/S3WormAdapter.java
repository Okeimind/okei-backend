package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.InvalidWormKeyException;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.WriteMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.DefaultRetention;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ObjectLockConfiguration;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetention;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * {@link WormPort} sobre a API S3 com Object Lock, com um bucket por ambiente.
 *
 * <p>O bucket sai do segundo segmento da chave ({@code checkpoints/production/...} vai ao de {@code
 * production}); a chave sem ambiente configurado nesse segmento é recusada sem requisição. O
 * adaptador só usa cinco operações da API: gravar objeto, ler uma versão, listar versões, ler a
 * retenção de uma versão e ler a configuração de bloqueio do bucket. A gravação não manda modo nem
 * data de retenção; vale a retenção padrão do bucket.
 *
 * <p>Depois de gravar, com ou sem a condição ({@link WriteMode}), o adaptador lista as versões da
 * chave e só devolve sucesso com uma versão, a que gravou: um provedor que ignora a condição em
 * silêncio cria a segunda, e é nessa listagem que ela aparece.
 *
 * <p>Nos dois modos, ele também lista logo antes, e não grava se a chave já aparece na listagem: a
 * segunda versão ficaria até o fim da retenção. Se essa listagem falha, nada é gravado. Listar e
 * gravar são dois passos, e isso estreita a corrida sem fechá-la. Quem a fecha é a condição: num
 * provedor sem ela, ou que a ignora, duas gravações que listam a chave vazia criam a segunda.
 *
 * <p>Toda chave sai da listagem de versões. A listagem comum esconde a chave com marcador de
 * exclusão no topo, e o objeto continua lá. O marcador e a chave de outro ambiente achada num
 * bucket geram log de aviso com o ambiente e a contagem.
 *
 * <p>Falha do provedor vira {@link WormException} com a operação, o status e o código. A exceção do
 * SDK não é anexada: a mensagem dela repete a resposta do provedor, com o bucket e a chave.
 */
public final class S3WormAdapter implements WormPort {

  private static final Logger LOG = LoggerFactory.getLogger(S3WormAdapter.class);

  /** O ano da retenção padrão do bucket, contado sem o dia do ano bissexto. */
  private static final int DAYS_PER_YEAR = 365;

  /**
   * Códigos de erro que vão para o log e a mensagem. O código é texto do provedor: fora da lista,
   * sai {@code other}, e nada que ele repita na resposta passa.
   */
  private static final Set<String> KNOWN_CODES =
      Set.of(
          "AccessDenied",
          "AuthorizationHeaderMalformed",
          "BadDigest",
          "ConditionalRequestConflict",
          "ExpiredToken",
          "InternalError",
          "InvalidAccessKeyId",
          "InvalidArgument",
          "InvalidBucketState",
          "InvalidRequest",
          "InvalidToken",
          "MethodNotAllowed",
          "NoSuchBucket",
          "NoSuchKey",
          "NoSuchObjectLockConfiguration",
          "NoSuchVersion",
          "NotImplemented",
          "ObjectLockConfigurationNotFoundError",
          "PermanentRedirect",
          "PreconditionFailed",
          "RequestTimeTooSkewed",
          "RequestTimeout",
          "ServiceUnavailable",
          "SignatureDoesNotMatch",
          "SlowDown",
          "TooManyRequests");

  private final S3WormClients clients;
  private final Map<String, Bucket> buckets;
  private final WriteMode writeMode;

  /** Bucket de um ambiente. */
  private record Bucket(String environment, String name) {}

  /** Versão de conteúdo de uma chave, na ordem em que o provedor respondeu. */
  private record Version(String key, String id, Instant lastModified) {}

  /** Todas as páginas de uma listagem de versões. */
  private record Listing(List<Version> versions, List<String> markedKeys) {}

  /**
   * @param buckets nome do bucket por ambiente, com o nome do ambiente como sai nas chaves
   */
  S3WormAdapter(S3WormClients clients, Map<String, String> buckets, WriteMode writeMode) {
    this.clients = Objects.requireNonNull(clients, "clients");
    this.writeMode = Objects.requireNonNull(writeMode, "writeMode");
    Map<String, Bucket> byEnvironment = new LinkedHashMap<>();
    buckets.forEach(
        (environment, name) -> byEnvironment.put(environment, new Bucket(environment, name)));
    this.buckets = Collections.unmodifiableMap(byEnvironment);
  }

  @Override
  public String putIfAbsent(String key, byte[] content) {
    Bucket bucket = bucketOf(key);
    if (!versionsOf(bucket, key).isEmpty()) {
      throw new WormObjectExistsException();
    }
    // O resumo do corpo é exigido pela API na gravação em bucket com retenção padrão
    PutObjectRequest.Builder request =
        PutObjectRequest.builder().bucket(bucket.name()).key(key).contentMD5(md5(content));
    if (writeMode == WriteMode.CONDITIONAL) {
      request.ifNoneMatch("*");
    }
    String written;
    try {
      written =
          clients.writer().putObject(request.build(), RequestBody.fromBytes(content)).versionId();
    } catch (RuntimeException e) {
      if (writeMode == WriteMode.CONDITIONAL && isError(e, 412, "PreconditionFailed")) {
        throw new WormObjectExistsException();
      }
      throw failure("put", bucket, e);
    }
    List<String> versions = versionsOf(bucket, key);
    if (versions.size() > 1) {
      throw new WormObjectExistsException();
    }
    if (written == null || !versions.equals(List.of(written))) {
      throw failure("put", bucket, "200", "unconfirmed_write");
    }
    return written;
  }

  @Override
  public Optional<byte[]> read(String key, String versionId) {
    Bucket bucket = bucketOf(key);
    if (versionId.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(
          clients
              .reader()
              .getObjectAsBytes(
                  request -> request.bucket(bucket.name()).key(key).versionId(versionId))
              .asByteArray());
    } catch (RuntimeException e) {
      if (isAbsent(e, bucket, key, versionId)) {
        return Optional.empty();
      }
      throw failure("read", bucket, e);
    }
  }

  @Override
  public List<String> list(String prefix) {
    WormPrefixes.requireValid(prefix);
    TreeSet<String> keys = new TreeSet<>();
    for (Bucket bucket : bucketsOf(prefix)) {
      Listing listing = listing(bucket, prefix);
      Set<String> foreign = new HashSet<>();
      for (Version version : listing.versions()) {
        if (bucket.environment().equals(environmentOf(version.key()))) {
          keys.add(version.key());
        } else {
          foreign.add(version.key());
        }
      }
      if (!foreign.isEmpty()) {
        LOG.warn(
            "worm bucket holds keys of another environment: environment={} count={}",
            bucket.environment(),
            foreign.size());
      }
      warnOfMarkers(bucket, listing.markedKeys().size());
    }
    return List.copyOf(keys);
  }

  @Override
  public List<String> versions(String key) {
    return versionsOf(bucketOf(key), key);
  }

  @Override
  public Optional<WormRetention> retention(String key, String versionId) {
    Bucket bucket = bucketOf(key);
    if (versionId.isBlank()) {
      return Optional.empty();
    }
    ObjectLockRetention reported;
    try {
      reported =
          clients
              .reader()
              .getObjectRetention(
                  request -> request.bucket(bucket.name()).key(key).versionId(versionId))
              .retention();
    } catch (RuntimeException e) {
      // O segundo código é o do servidor S3 local para o bucket sem Object Lock
      if (isError(e, 404, "NoSuchObjectLockConfiguration")
          || isError(e, 404, "ObjectLockConfigurationNotFoundError")) {
        return Optional.of(new WormRetention(WormLockMode.NONE, null));
      }
      if (isAbsent(e, bucket, key, versionId)) {
        return Optional.empty();
      }
      // Bucket sem Object Lock: a API recusa a consulta da versão, e nenhuma versão tem retenção
      if (isError(e, 400, "InvalidRequest") && lockOf(bucket).mode() == WormLockMode.NONE) {
        return Optional.of(new WormRetention(WormLockMode.NONE, null));
      }
      throw failure("retention", bucket, e);
    }
    if (reported == null || reported.retainUntilDate() == null) {
      throw unreadable("retention", bucket);
    }
    return Optional.of(
        new WormRetention(
            modeOf(reported.mode(), "retention", bucket), reported.retainUntilDate()));
  }

  @Override
  public WormBucketLock bucketLock(WormEnvironment environment) {
    Bucket bucket = buckets.get(environment.value());
    if (bucket == null) {
      throw new WormException("no WORM bucket is configured for the environment");
    }
    return lockOf(bucket);
  }

  private WormBucketLock lockOf(Bucket bucket) {
    ObjectLockConfiguration configuration;
    try {
      configuration =
          clients
              .reader()
              .getObjectLockConfiguration(request -> request.bucket(bucket.name()))
              .objectLockConfiguration();
    } catch (RuntimeException e) {
      if (isError(e, 404, "ObjectLockConfigurationNotFoundError")) {
        return new WormBucketLock(WormLockMode.NONE, null);
      }
      throw failure("bucket_lock", bucket, e);
    }
    if (configuration == null || configuration.objectLockEnabled() != ObjectLockEnabled.ENABLED) {
      throw unreadable("bucket_lock", bucket);
    }
    if (configuration.rule() == null) {
      // Bloqueio ligado sem retenção padrão. O tipo da porta representa esse estado com a retenção
      // nula, que a regra do modo compliance recusa como retenção curta
      return new WormBucketLock(WormLockMode.COMPLIANCE, null);
    }
    DefaultRetention retention = configuration.rule().defaultRetention();
    if (retention == null) {
      throw unreadable("bucket_lock", bucket);
    }
    WormLockMode mode = modeOf(retention.mode(), "bucket_lock", bucket);
    boolean days = retention.days() != null && retention.days() > 0;
    boolean years = retention.years() != null && retention.years() > 0;
    if (days == years) {
      throw unreadable("bucket_lock", bucket);
    }
    return new WormBucketLock(
        mode, Duration.ofDays(days ? retention.days() : (long) retention.years() * DAYS_PER_YEAR));
  }

  private static WormLockMode modeOf(
      @Nullable ObjectLockRetentionMode mode, String operation, Bucket bucket) {
    if (mode == ObjectLockRetentionMode.COMPLIANCE) {
      return WormLockMode.COMPLIANCE;
    }
    if (mode == ObjectLockRetentionMode.GOVERNANCE) {
      return WormLockMode.GOVERNANCE;
    }
    throw unreadable(operation, bucket);
  }

  // Rota

  private Bucket bucketOf(String key) {
    WormPort.requireValidKey(key);
    Bucket bucket = buckets.get(environmentOf(key));
    if (bucket == null) {
      throw new InvalidWormKeyException();
    }
    return bucket;
  }

  /** O segundo segmento da chave; vazio quando ela não tem um. */
  private static String environmentOf(String key) {
    String[] segments = key.split("/", 3);
    return segments.length < 2 ? "" : segments[1];
  }

  /** O bucket do ambiente quando o prefixo já o fecha com a barra; senão, os de todos. */
  private Iterable<Bucket> bucketsOf(String prefix) {
    String[] segments = prefix.split("/", 3);
    Bucket bucket = segments.length < 3 ? null : buckets.get(segments[1]);
    return bucket == null ? buckets.values() : List.of(bucket);
  }

  // Listagem de versões

  /**
   * Versões de conteúdo da chave exata, da mais antiga para a mais nova. O provedor lista por
   * prefixo e devolve a mais nova primeiro; no mesmo instante, vale a ordem inversa da resposta.
   */
  private List<String> versionsOf(Bucket bucket, String key) {
    Listing listing = listing(bucket, key);
    warnOfMarkers(bucket, (int) listing.markedKeys().stream().filter(key::equals).count());
    List<Version> versions = new ArrayList<>(listing.versions());
    versions.removeIf(version -> !version.key().equals(key));
    Collections.reverse(versions);
    versions.sort(Comparator.comparing(Version::lastModified));
    return versions.stream().map(Version::id).toList();
  }

  /** Lista até o fim; a página sem continuação utilizável é falha, nunca o fim da lista. */
  private Listing listing(Bucket bucket, String prefix) {
    List<Version> versions = new ArrayList<>();
    List<String> markedKeys = new ArrayList<>();
    String keyMarker = null;
    String versionIdMarker = null;
    while (true) {
      String fromKey = keyMarker;
      String fromVersion = versionIdMarker;
      ListObjectVersionsResponse page =
          call(
              "list_versions",
              bucket,
              () ->
                  clients
                      .reader()
                      .listObjectVersions(request ->
                          request
                              .bucket(bucket.name())
                              .prefix(prefix)
                              .keyMarker(fromKey)
                              .versionIdMarker(fromVersion)));
      for (ObjectVersion version : page.versions()) {
        if (version.key() == null
            || version.versionId() == null
            || version.lastModified() == null) {
          throw unreadable("list_versions", bucket);
        }
        if (version.key().startsWith(prefix)) {
          versions.add(new Version(version.key(), version.versionId(), version.lastModified()));
        }
      }
      for (DeleteMarkerEntry marker : page.deleteMarkers()) {
        if (marker.key() == null) {
          throw unreadable("list_versions", bucket);
        }
        markedKeys.add(marker.key());
      }
      if (page.isTruncated() == null) {
        throw unreadable("list_versions", bucket);
      }
      if (!page.isTruncated()) {
        return new Listing(versions, markedKeys);
      }
      keyMarker = page.nextKeyMarker();
      versionIdMarker = page.nextVersionIdMarker();
      if (keyMarker == null
          || keyMarker.equals(fromKey) && Objects.equals(versionIdMarker, fromVersion)) {
        throw unreadable("list_versions", bucket);
      }
    }
  }

  private static void warnOfMarkers(Bucket bucket, int count) {
    if (count > 0) {
      LOG.warn(
          "worm bucket holds delete markers: environment={} count={}", bucket.environment(), count);
    }
  }

  // Falhas

  /**
   * A versão não existe, ou é um marcador de exclusão. A API responde 404 para a que não existe;
   * para o identificador malformado (400) e o de um marcador (405), a listagem de versões confirma,
   * porque os mesmos status servem a outras falhas.
   */
  private boolean isAbsent(RuntimeException e, Bucket bucket, String key, String versionId) {
    if (isError(e, 404, "NoSuchKey") || isError(e, 404, "NoSuchVersion")) {
      return true;
    }
    return e instanceof AwsServiceException service
        && (service.statusCode() == 400 || service.statusCode() == 405)
        && !versionsOf(bucket, key).contains(versionId);
  }

  private static boolean isError(RuntimeException e, int status, String code) {
    return e instanceof AwsServiceException service
        && service.statusCode() == status
        && code.equals(codeOf(service));
  }

  private static String codeOf(AwsServiceException e) {
    String code = e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode();
    return code != null && KNOWN_CODES.contains(code) ? code : "other";
  }

  private static <T> T call(String operation, Bucket bucket, Supplier<T> request) {
    try {
      return request.get();
    } catch (RuntimeException e) {
      throw failure(operation, bucket, e);
    }
  }

  private static WormException failure(String operation, Bucket bucket, RuntimeException e) {
    if (e instanceof WormException worm) {
      return worm;
    }
    if (e instanceof AwsServiceException service) {
      return failure(operation, bucket, String.valueOf(service.statusCode()), codeOf(service));
    }
    Throwable root = e;
    while (root.getCause() != null && !(root instanceof ApiCallAttemptTimeoutException)) {
      root = root.getCause();
    }
    return failure(operation, bucket, "none", root.getClass().getSimpleName());
  }

  private static WormException unreadable(String operation, Bucket bucket) {
    return failure(operation, bucket, "200", "unreadable_response");
  }

  private static WormException failure(
      String operation, Bucket bucket, String status, String code) {
    LOG.warn(
        "worm provider call failed: operation={} environment={} status={} code={}",
        operation,
        bucket.environment(),
        status,
        code);
    return new WormException("WORM " + operation + " failed: status=" + status + " code=" + code);
  }

  private static String md5(byte[] content) {
    try {
      return Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("MD5 is required by the Java platform", e);
    }
  }

  @Override
  public String toString() {
    return "S3WormAdapter";
  }
}
