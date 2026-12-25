package io.github.okeimind.shared.adapters.worm;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Servidor S3 simulado, em memória e no loopback, com o que o JDK traz. Existe só nos testes.
 *
 * <p>Atende as cinco operações que o {@link S3WormAdapter} usa e as administrativas da {@link
 * ObjectLockProbe}. A resposta de cada operação de Object Lock segue a documentação da API S3, sem
 * imitar um provedor. Guarda cada requisição, com o subrecurso e os cabeçalhos, e conta as
 * conexões. O teste escolhe as falhas, o atraso, o tamanho da página e os desvios do provedor
 * (ignorar a condição de escrita, apagar versão protegida, aceitar encurtar a retenção).
 *
 * <p>O que ele não prova: modo compliance e retenção de um provedor real, identidades separadas e
 * qualquer comportamento fora da documentação.
 */
public final class SimulatedS3 implements AutoCloseable {

  public static final String REGION = "us-east-1";

  private static final Pattern VERSION_ID = Pattern.compile("v[0-9a-f]{32}");
  private static final Pattern CREDENTIAL = Pattern.compile("Credential=([^/]+)/");

  /** Uma requisição recebida, já com o bucket no caminho separado da chave. */
  public record Request(
      String method,
      String bucket,
      String key,
      Map<String, String> query,
      Map<String, String> headers,
      byte[] body) {

    /** Nome da operação na API S3, pelo método, pelo caminho e pelo subrecurso. */
    public String operation() {
      boolean object = !key.isEmpty();
      if (method.equals("GET") && object) {
        if (query.containsKey("retention")) {
          return "GetObjectRetention";
        }
        return query.containsKey("versionId") ? "GetObjectVersion" : "GetObject";
      }
      if (method.equals("GET")) {
        if (query.containsKey("versions")) {
          return "ListObjectVersions";
        }
        return query.containsKey("object-lock") ? "GetObjectLockConfiguration" : "ListObjects";
      }
      if (method.equals("PUT") && object) {
        if (query.containsKey("retention")) {
          return "PutObjectRetention";
        }
        return query.containsKey("legal-hold") ? "PutObjectLegalHold" : "PutObject";
      }
      if (method.equals("PUT")) {
        if (query.containsKey("object-lock")) {
          return "PutObjectLockConfiguration";
        }
        return query.containsKey("versioning") ? "PutBucketVersioning" : "CreateBucket";
      }
      if (method.equals("DELETE") && object) {
        return query.containsKey("versionId") ? "DeleteObjectVersion" : "DeleteObject";
      }
      return method + " " + query.keySet();
    }

    /** Nomes dos cabeçalhos de Object Lock da requisição. */
    public List<String> objectLockHeaders() {
      return headers.keySet().stream()
          .filter(name -> name.startsWith("x-amz-object-lock-") || name.contains("bypass"))
          .sorted()
          .toList();
    }
  }

  /** Versão de conteúdo ou marcador de exclusão ({@code content} nulo). */
  private static final class StoredVersion {
    final String id = "v" + UUID.randomUUID().toString().replace("-", "");
    final byte @Nullable [] content;
    final Instant lastModified;
    @Nullable String mode;
    @Nullable Instant retainUntil;

    StoredVersion(byte @Nullable [] content, Instant lastModified) {
      this.content = content;
      this.lastModified = lastModified;
    }
  }

  private static final class Bucket {
    boolean objectLock;
    @Nullable String defaultMode;
    int days;
    int years;
    final TreeMap<String, List<StoredVersion>> objects = new TreeMap<>();
  }

  private record Reply(int status, Map<String, String> headers, byte[] body) {}

  private enum Cut {
    NONE,
    BEFORE_THE_RESPONSE,
    INSIDE_THE_BODY,
    TRICKLE
  }

  /** Falha de uma operação; {@code apply} faz o efeito da requisição antes dela. */
  private static final class Fault {
    final String operation;
    final boolean apply;
    final Duration delay;
    final Cut cut;
    final @Nullable Reply reply;
    int remaining;

    Fault(
        String operation,
        boolean apply,
        Duration delay,
        Cut cut,
        @Nullable Reply reply,
        int times) {
      this.operation = operation;
      this.apply = apply;
      this.delay = delay;
      this.cut = cut;
      this.reply = reply;
      this.remaining = times;
    }
  }

  private final Clock clock;
  private final ServerSocket server;
  private final Map<String, Bucket> buckets = new LinkedHashMap<>();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final List<Request> history = new CopyOnWriteArrayList<>();
  private final List<String> errorBodies = new CopyOnWriteArrayList<>();
  private final List<Fault> faults = new ArrayList<>();
  private final AtomicInteger connections = new AtomicInteger();

  private int pageSize = 1000;
  private boolean ignoreCondition;
  private boolean deleteProtectedVersions;
  private boolean acceptShorterRetention;
  private boolean oldestFirst;
  private @Nullable Runnable beforeNextListing;
  private @Nullable Runnable beforeNextWrite;

  private SimulatedS3(Clock clock) throws IOException {
    this.clock = clock;
    this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(this::accept);
  }

  public static SimulatedS3 start(Clock clock) {
    try {
      return new SimulatedS3(clock);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  public URI endpoint() {
    return URI.create("http://127.0.0.1:" + server.getLocalPort());
  }

  @Override
  public void close() {
    try {
      server.close();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  // O que o teste vê

  public List<Request> requests() {
    return List.copyOf(requests);
  }

  /** Tudo o que chegou desde a subida, também depois de {@link #forgetRequests}. */
  public List<Request> history() {
    return List.copyOf(history);
  }

  /** Corpos de erro devolvidos, com o bucket, a chave e a chave de acesso dentro. */
  public List<String> errorBodies() {
    return List.copyOf(errorBodies);
  }

  public long count(String operation) {
    return requests.stream().filter(request -> request.operation().equals(operation)).count();
  }

  public long countOn(String bucket) {
    return requests.stream().filter(request -> request.bucket().equals(bucket)).count();
  }

  public int connections() {
    return connections.get();
  }

  public void forgetRequests() {
    requests.clear();
  }

  // O que a administração da conta faz, sem passar pela API

  /** Bucket com Object Lock e retenção padrão no modo e no prazo dados. */
  public synchronized SimulatedS3 lockedBucket(String name, String mode, int days) {
    Bucket bucket = new Bucket();
    bucket.objectLock = true;
    bucket.defaultMode = mode;
    bucket.days = days;
    buckets.put(name, bucket);
    return this;
  }

  /** Bucket em modo compliance com a retenção padrão em anos. */
  public synchronized SimulatedS3 bucketLockedInYears(String name, int years) {
    lockedBucket(name, "COMPLIANCE", 0);
    buckets.get(name).years = years;
    return this;
  }

  /** Bucket com Object Lock ligado e sem retenção padrão. */
  public synchronized SimulatedS3 bucketWithoutDefaultRetention(String name) {
    lockedBucket(name, "COMPLIANCE", 0);
    buckets.get(name).defaultMode = null;
    return this;
  }

  /** Bucket com versões e sem Object Lock. */
  public synchronized SimulatedS3 plainBucket(String name) {
    buckets.put(name, new Bucket());
    return this;
  }

  /** Muda só a configuração de bloqueio do bucket; os objetos e as retenções deles ficam. */
  public synchronized void relock(
      String name, boolean objectLock, @Nullable String mode, int days) {
    Bucket bucket = buckets.get(name);
    bucket.objectLock = objectLock;
    bucket.defaultMode = mode;
    bucket.days = days;
    bucket.years = 0;
  }

  /** Retenção que cada versão de conteúdo do bucket passa a ter. */
  public synchronized void retainEveryVersion(
      String name, @Nullable String mode, @Nullable Instant until) {
    buckets.get(name).objects.values().stream()
        .flatMap(List::stream)
        .filter(version -> version.content != null)
        .forEach(version -> {
          version.mode = mode;
          version.retainUntil = until;
        });
  }

  /** Grava direto no bucket, sem condição; devolve o identificador da versão. */
  public synchronized String write(String bucket, String key, byte[] content) {
    return store(buckets.get(bucket), key, content).id;
  }

  /** Cria um marcador de exclusão no topo da chave. */
  public synchronized String mark(String bucket, String key) {
    StoredVersion marker = new StoredVersion(null, clock.instant());
    buckets.get(bucket).objects.computeIfAbsent(key, k -> new ArrayList<>()).add(marker);
    return marker.id;
  }

  /** Versões de conteúdo da chave, na ordem de gravação. */
  public synchronized List<String> stored(String bucket, String key) {
    return buckets.get(bucket).objects.getOrDefault(key, List.of()).stream()
        .filter(version -> version.content != null)
        .map(version -> version.id)
        .toList();
  }

  // Desvios do provedor

  public synchronized SimulatedS3 pageSize(int size) {
    pageSize = size;
    return this;
  }

  public synchronized SimulatedS3 ignoringTheWriteCondition() {
    ignoreCondition = true;
    return this;
  }

  public synchronized SimulatedS3 deletingProtectedVersions() {
    deleteProtectedVersions = true;
    return this;
  }

  public synchronized SimulatedS3 acceptingShorterRetention() {
    acceptShorterRetention = true;
    return this;
  }

  /** A listagem devolve a versão mais antiga primeiro, fora da ordem documentada. */
  public synchronized SimulatedS3 listingOldestFirst() {
    oldestFirst = true;
    return this;
  }

  /** Roda uma vez, entre a chegada da próxima listagem de versões e a resposta dela. */
  public synchronized void beforeNextListing(Runnable action) {
    beforeNextListing = action;
  }

  /** Roda uma vez, entre a chegada da próxima gravação de objeto e o efeito dela. */
  public synchronized void beforeNextWrite(Runnable action) {
    beforeNextWrite = action;
  }

  // Falhas

  /** Toda requisição da operação, ou as próximas {@code times}, recebe o erro. */
  public void failing(String operation, int status, String code, int times) {
    fault(new Fault(operation, false, Duration.ZERO, Cut.NONE, error(status, code, null), times));
  }

  /** A operação responde 200 com o corpo dado. */
  public void answering(String operation, String body) {
    Reply reply = new Reply(200, Map.of(), body.getBytes(StandardCharsets.UTF_8));
    fault(new Fault(operation, false, Duration.ZERO, Cut.NONE, reply, Integer.MAX_VALUE));
  }

  /** A operação demora; com {@code apply}, o efeito acontece antes da espera. */
  public void delaying(String operation, Duration delay, boolean apply) {
    fault(new Fault(operation, apply, delay, Cut.NONE, null, Integer.MAX_VALUE));
  }

  /** A conexão cai depois de a requisição ser lida inteira e aplicada, antes da resposta. */
  public void droppingBeforeTheResponse(String operation) {
    fault(
        new Fault(
            operation, true, Duration.ZERO, Cut.BEFORE_THE_RESPONSE, null, Integer.MAX_VALUE));
  }

  /** A conexão cai no meio do corpo da resposta. */
  public void droppingInsideTheBody(String operation) {
    fault(new Fault(operation, true, Duration.ZERO, Cut.INSIDE_THE_BODY, null, Integer.MAX_VALUE));
  }

  /** O corpo da resposta chega um byte por vez, com uma pausa entre eles. */
  public void trickling(String operation, Duration pause) {
    fault(new Fault(operation, true, pause, Cut.TRICKLE, null, Integer.MAX_VALUE));
  }

  public synchronized void healthy() {
    faults.clear();
  }

  private synchronized void fault(Fault fault) {
    faults.add(fault);
  }

  // Operações da API

  private Reply handle(Request request) {
    Runnable action = null;
    synchronized (this) {
      if (request.operation().equals("ListObjectVersions")) {
        action = beforeNextListing;
        beforeNextListing = null;
      } else if (request.operation().equals("PutObject")) {
        action = beforeNextWrite;
        beforeNextWrite = null;
      }
    }
    if (action != null) {
      action.run();
    }
    synchronized (this) {
      Bucket bucket = buckets.get(request.bucket());
      String operation = request.operation();
      if (operation.equals("CreateBucket")) {
        Bucket created = new Bucket();
        created.objectLock =
            "true".equalsIgnoreCase(request.headers().get("x-amz-bucket-object-lock-enabled"));
        buckets.put(request.bucket(), created);
        return ok("");
      }
      if (bucket == null) {
        return error(404, "NoSuchBucket", request);
      }
      return switch (operation) {
        case "PutObject" -> putObject(bucket, request);
        case "GetObjectVersion", "GetObject" -> getObject(bucket, request);
        case "ListObjectVersions" -> listVersions(bucket, request);
        case "ListObjects" -> listObjects(bucket, request);
        case "GetObjectRetention" -> getRetention(bucket, request);
        case "PutObjectRetention" -> putRetention(bucket, request);
        case "GetObjectLockConfiguration" -> getLock(bucket, request);
        case "PutObjectLockConfiguration" -> putLock(bucket, request);
        case "DeleteObject", "DeleteObjectVersion" -> delete(bucket, request);
        default -> error(501, "NotImplemented", request);
      };
    }
  }

  private StoredVersion store(Bucket bucket, String key, byte[] content) {
    StoredVersion version = new StoredVersion(content.clone(), clock.instant());
    if (bucket.objectLock && bucket.defaultMode != null) {
      version.mode = bucket.defaultMode;
      version.retainUntil =
          version.lastModified.plus(bucket.days + 365L * bucket.years, ChronoUnit.DAYS);
    }
    bucket.objects.computeIfAbsent(key, k -> new ArrayList<>()).add(version);
    return version;
  }

  private Reply putObject(Bucket bucket, Request request) {
    String md5 = request.headers().get("content-md5");
    boolean checksum =
        request.headers().keySet().stream().anyMatch(name -> name.startsWith("x-amz-checksum-"));
    if (bucket.objectLock && bucket.defaultMode != null && md5 == null && !checksum) {
      return error(400, "InvalidRequest", request);
    }
    if (md5 != null && !md5.equals(md5(request.body()))) {
      return error(400, "BadDigest", request);
    }
    List<StoredVersion> versions = bucket.objects.getOrDefault(request.key(), List.of());
    boolean exists = !versions.isEmpty() && versions.getLast().content != null;
    if ("*".equals(request.headers().get("if-none-match")) && exists && !ignoreCondition) {
      return error(412, "PreconditionFailed", request);
    }
    StoredVersion version = store(bucket, request.key(), request.body());
    String mode = request.headers().get("x-amz-object-lock-mode");
    if (mode != null) {
      version.mode = mode;
      version.retainUntil =
          Instant.parse(request.headers().get("x-amz-object-lock-retain-until-date"));
    }
    return new Reply(200, Map.of("x-amz-version-id", version.id, "ETag", "\"etag\""), new byte[0]);
  }

  private Reply getObject(Bucket bucket, Request request) {
    List<StoredVersion> versions = bucket.objects.get(request.key());
    if (versions == null) {
      return error(404, "NoSuchKey", request);
    }
    String id = request.query().get("versionId");
    StoredVersion version = id == null ? versions.getLast() : find(versions, id);
    if (version == null) {
      return missingVersion(id, request);
    }
    if (version.content == null) {
      Reply reply =
          error(id == null ? 404 : 405, id == null ? "NoSuchKey" : "MethodNotAllowed", request);
      return new Reply(reply.status(), Map.of("x-amz-delete-marker", "true"), reply.body());
    }
    return new Reply(200, Map.of("x-amz-version-id", version.id), version.content);
  }

  private static @Nullable StoredVersion find(List<StoredVersion> versions, String id) {
    return versions.stream().filter(version -> version.id.equals(id)).findFirst().orElse(null);
  }

  /** Identificador bem formado que não existe dá 404; malformado, 400. */
  private static Reply missingVersion(String id, Request request) {
    return VERSION_ID.matcher(id).matches()
        ? error(404, "NoSuchVersion", request)
        : error(400, "InvalidArgument", request);
  }

  private record Entry(String key, StoredVersion version, boolean latest) {}

  /** Chaves em ordem crescente e, em cada uma, a versão mais nova primeiro. */
  private Reply listVersions(Bucket bucket, Request request) {
    String prefix = request.query().getOrDefault("prefix", "");
    List<Entry> entries = new ArrayList<>();
    bucket.objects.forEach((key, versions) -> {
      if (key.startsWith(prefix)) {
        List<Entry> ofKey = new ArrayList<>();
        for (int i = versions.size() - 1; i >= 0; i--) {
          ofKey.add(new Entry(key, versions.get(i), i == versions.size() - 1));
        }
        entries.addAll(oldestFirst ? ofKey.reversed() : ofKey);
      }
    });
    int from = 0;
    String keyMarker = request.query().get("key-marker");
    String versionMarker = request.query().get("version-id-marker");
    if (keyMarker != null) {
      while (from < entries.size()
          && !(entries.get(from).key().equals(keyMarker)
              && entries.get(from).version().id.equals(versionMarker))) {
        from++;
      }
      from++;
    }
    int asked = Integer.parseInt(request.query().getOrDefault("max-keys", "1000"));
    int to = Math.min(entries.size(), from + Math.min(asked, pageSize));
    boolean truncated = to < entries.size();
    StringBuilder xml = new StringBuilder("<ListVersionsResult>");
    xml.append("<Name>").append(request.bucket()).append("</Name>");
    xml.append("<IsTruncated>").append(truncated).append("</IsTruncated>");
    if (truncated) {
      Entry last = entries.get(to - 1);
      xml.append("<NextKeyMarker>").append(last.key()).append("</NextKeyMarker>");
      xml.append("<NextVersionIdMarker>")
          .append(last.version().id)
          .append("</NextVersionIdMarker>");
    }
    for (Entry entry : entries.subList(Math.min(from, to), to)) {
      String element = entry.version().content == null ? "DeleteMarker" : "Version";
      xml.append("<").append(element).append("><Key>").append(entry.key()).append("</Key>");
      xml.append("<VersionId>").append(entry.version().id).append("</VersionId>");
      xml.append("<IsLatest>").append(entry.latest()).append("</IsLatest>");
      xml.append("<LastModified>")
          .append(entry.version().lastModified.truncatedTo(ChronoUnit.SECONDS))
          .append("</LastModified></")
          .append(element)
          .append(">");
    }
    return ok(xml.append("</ListVersionsResult>").toString());
  }

  /** A listagem comum esconde a chave com marcador de exclusão no topo. */
  private Reply listObjects(Bucket bucket, Request request) {
    String prefix = request.query().getOrDefault("prefix", "");
    StringBuilder xml = new StringBuilder("<ListBucketResult><IsTruncated>false</IsTruncated>");
    bucket.objects.forEach((key, versions) -> {
      if (key.startsWith(prefix) && versions.getLast().content != null) {
        xml.append("<Contents><Key>").append(key).append("</Key></Contents>");
      }
    });
    return ok(xml.append("</ListBucketResult>").toString());
  }

  private Reply getRetention(Bucket bucket, Request request) {
    if (!bucket.objectLock) {
      return error(400, "InvalidRequest", request);
    }
    List<StoredVersion> versions = bucket.objects.get(request.key());
    if (versions == null) {
      return error(404, "NoSuchKey", request);
    }
    String id = request.query().get("versionId");
    StoredVersion version = find(versions, id);
    if (version == null) {
      return missingVersion(id, request);
    }
    if (version.content == null) {
      return error(405, "MethodNotAllowed", request);
    }
    if (version.mode == null) {
      return error(404, "NoSuchObjectLockConfiguration", request);
    }
    return ok(
        "<Retention><Mode>"
            + version.mode
            + "</Mode><RetainUntilDate>"
            + version.retainUntil
            + "</RetainUntilDate></Retention>");
  }

  private Reply putRetention(Bucket bucket, Request request) {
    StoredVersion version =
        find(
            bucket.objects.getOrDefault(request.key(), List.of()),
            request.query().getOrDefault("versionId", ""));
    if (version == null) {
      return error(404, "NoSuchVersion", request);
    }
    Instant until = Instant.parse(element(request.body(), "RetainUntilDate"));
    if ("COMPLIANCE".equals(version.mode)
        && until.isBefore(version.retainUntil)
        && !acceptShorterRetention) {
      return error(403, "AccessDenied", request);
    }
    version.mode = element(request.body(), "Mode");
    version.retainUntil = until;
    return ok("");
  }

  private Reply getLock(Bucket bucket, Request request) {
    if (!bucket.objectLock) {
      return error(404, "ObjectLockConfigurationNotFoundError", request);
    }
    String rule = "";
    if (bucket.defaultMode != null) {
      String period =
          bucket.years > 0
              ? "<Years>" + bucket.years + "</Years>"
              : "<Days>" + bucket.days + "</Days>";
      rule =
          "<Rule><DefaultRetention><Mode>"
              + bucket.defaultMode
              + "</Mode>"
              + period
              + "</DefaultRetention></Rule>";
    }
    return ok(
        "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled>"
            + rule
            + "</ObjectLockConfiguration>");
  }

  private Reply putLock(Bucket bucket, Request request) {
    bucket.objectLock = true;
    bucket.defaultMode = element(request.body(), "Mode");
    bucket.days = Integer.parseInt(element(request.body(), "Days"));
    return ok("");
  }

  private Reply delete(Bucket bucket, Request request) {
    List<StoredVersion> versions = bucket.objects.get(request.key());
    String id = request.query().get("versionId");
    if (id == null) {
      String marker = mark(request.bucket(), request.key());
      return new Reply(
          204, Map.of("x-amz-delete-marker", "true", "x-amz-version-id", marker), new byte[0]);
    }
    StoredVersion version = versions == null ? null : find(versions, id);
    if (version == null) {
      return error(404, "NoSuchVersion", request);
    }
    boolean retained = version.retainUntil != null && version.retainUntil.isAfter(clock.instant());
    if ("COMPLIANCE".equals(version.mode) && retained && !deleteProtectedVersions) {
      return error(403, "AccessDenied", request);
    }
    versions.remove(version);
    return new Reply(204, Map.of(), new byte[0]);
  }

  private static String element(byte[] body, String name) {
    Matcher matcher =
        Pattern.compile("<" + name + ">([^<]*)</" + name + ">")
            .matcher(new String(body, StandardCharsets.UTF_8));
    return matcher.find() ? matcher.group(1) : "";
  }

  private static Reply ok(String body) {
    return new Reply(200, Map.of(), body.getBytes(StandardCharsets.UTF_8));
  }

  /** O erro repete o bucket, a chave e a chave de acesso, como o corpo de erro de um provedor. */
  private static Reply error(int status, String code, @Nullable Request request) {
    StringBuilder xml = new StringBuilder("<Error><Code>").append(code).append("</Code>");
    if (request != null) {
      Matcher credential = CREDENTIAL.matcher(request.headers().getOrDefault("authorization", ""));
      String accessKey = credential.find() ? credential.group(1) : "";
      xml.append("<Message>refused ").append(request.key()).append("</Message>");
      xml.append("<BucketName>").append(request.bucket()).append("</BucketName>");
      xml.append("<Key>").append(request.key()).append("</Key>");
      xml.append("<AWSAccessKeyId>").append(accessKey).append("</AWSAccessKeyId>");
    }
    return new Reply(
        status, Map.of(), xml.append("</Error>").toString().getBytes(StandardCharsets.UTF_8));
  }

  static String md5(byte[] content) {
    try {
      return Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  // HTTP

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket socket = server.accept();
        connections.incrementAndGet();
        Thread.ofVirtual().start(() -> serve(socket));
      } catch (IOException e) {
        return;
      }
    }
  }

  private void serve(Socket socket) {
    try (socket) {
      InputStream in = new BufferedInputStream(socket.getInputStream());
      OutputStream out = new BufferedOutputStream(socket.getOutputStream());
      Request request;
      while ((request = readRequest(in)) != null) {
        requests.add(request);
        history.add(request);
        Fault fault = faultOf(request);
        Reply reply = fault == null || fault.apply ? handle(request) : null;
        Cut cut = Cut.NONE;
        if (fault != null) {
          if (fault.cut != Cut.TRICKLE) {
            Thread.sleep(fault.delay);
          }
          cut = fault.cut;
          if (fault.reply != null) {
            reply =
                fault.reply.status() == 200
                    ? fault.reply
                    : error(fault.reply.status(), element(fault.reply.body(), "Code"), request);
          } else if (reply == null) {
            reply = handle(request);
          }
        }
        if (cut == Cut.BEFORE_THE_RESPONSE) {
          return;
        }
        if (cut == Cut.TRICKLE) {
          write(out, new Reply(reply.status(), reply.headers(), new byte[0]), Cut.TRICKLE);
          for (int i = 0; i < 64; i++) {
            Thread.sleep(fault.delay);
            out.write('x');
            out.flush();
          }
          continue;
        }
        if (reply.status() >= 400) {
          errorBodies.add(new String(reply.body(), StandardCharsets.UTF_8));
        }
        write(out, reply, cut);
        if (cut == Cut.INSIDE_THE_BODY) {
          return;
        }
      }
    } catch (IOException e) {
      // o cliente desistiu da conexão
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private synchronized @Nullable Fault faultOf(Request request) {
    for (Fault fault : faults) {
      if (fault.operation.equals(request.operation()) && fault.remaining > 0) {
        fault.remaining--;
        return fault;
      }
    }
    return null;
  }

  private static void write(OutputStream out, Reply reply, Cut cut) throws IOException {
    StringBuilder head = new StringBuilder("HTTP/1.1 ").append(reply.status()).append(" X\r\n");
    reply
        .headers()
        .forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
    if (reply.status() != 204) {
      int announced = reply.body().length + (cut == Cut.TRICKLE ? 64 : 0);
      head.append("Content-Length: ").append(announced).append("\r\n");
    }
    out.write(head.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
    int sent = cut == Cut.INSIDE_THE_BODY ? reply.body().length / 2 : reply.body().length;
    out.write(reply.body(), 0, sent);
    out.flush();
  }

  private static @Nullable Request readRequest(InputStream in) throws IOException {
    String start = readLine(in);
    if (start == null || start.isEmpty()) {
      return null;
    }
    String[] parts = start.split(" ");
    Map<String, String> headers = new TreeMap<>();
    String line;
    while ((line = readLine(in)) != null && !line.isEmpty()) {
      int colon = line.indexOf(':');
      headers.put(
          line.substring(0, colon).toLowerCase(Locale.ROOT), line.substring(colon + 1).strip());
    }
    byte[] body = in.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0")));
    String[] target = parts[1].split("\\?", 2);
    Map<String, String> query = new TreeMap<>();
    if (target.length == 2) {
      for (String parameter : target[1].split("&")) {
        String[] pair = parameter.split("=", 2);
        query.put(decode(pair[0]), pair.length == 2 ? decode(pair[1]) : "");
      }
    }
    String path = decode(target[0].substring(1));
    int slash = path.indexOf('/');
    String bucket = slash < 0 ? path : path.substring(0, slash);
    String key = slash < 0 ? "" : path.substring(slash + 1);
    return new Request(parts[0], bucket, key, query, headers, body);
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }

  private static @Nullable String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    int next;
    while ((next = in.read()) >= 0) {
      if (next == '\n') {
        String text = line.toString(StandardCharsets.UTF_8);
        return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
      }
      line.write(next);
    }
    return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
  }
}
