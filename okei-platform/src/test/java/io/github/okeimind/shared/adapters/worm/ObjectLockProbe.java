package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.adapters.worm.S3WormProperties.Settings;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.WriteMode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DefaultRetention;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ObjectLockConfiguration;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetention;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

/**
 * Sonda de Object Lock: roda nove operações contra um servidor S3 e dá um veredito a cada uma,
 * comparando a resposta com a documentação da API. Usa os mesmos clientes do {@link S3WormAdapter}.
 *
 * <p>Cria o bucket e grava nele com retenção em modo compliance: o que ela grava não se apaga antes
 * do fim da retenção. Roda só em bucket que existe para ela. Como rodar num provedor está em {@code
 * docs/dev/anchor.md}.
 */
final class ObjectLockProbe {

  static final String PREFIX = "okei.probe.s3";

  /** Itens que precisam atender para o provedor servir como WORM. */
  static final Set<Character> REQUIRED = Set.of('a', 'b', 'c', 'f', 'g', 'i');

  static final int LISTED_OBJECTS = 1001;

  enum Verdict {
    MEETS("atende"),
    DIVERGES("diverge"),
    FAILS("não atende");

    final String text;

    Verdict(String text) {
      this.text = text;
    }
  }

  record Result(char item, String operation, Verdict verdict, String detail) {}

  /** Relatório da sonda, sem endereço, credencial nem nome de bucket. */
  record Report(String target, List<Result> results) {

    Verdict verdict(char item) {
      return results.stream()
          .filter(result -> result.item() == item)
          .findFirst()
          .orElseThrow()
          .verdict();
    }

    /** Itens obrigatórios que não deram atende, inclusive o que não aparece no relatório. */
    List<String> requiredOutOfPlace() {
      List<String> out = new ArrayList<>();
      for (char item : new TreeSet<>(REQUIRED)) {
        String verdict =
            results.stream()
                .filter(result -> result.item() == item)
                .findFirst()
                .map(result -> result.verdict().text)
                .orElse("não executada");
        if (!verdict.equals(Verdict.MEETS.text)) {
          out.add("(" + item + ") " + verdict);
        }
      }
      return out;
    }

    WriteMode writeMode() {
      return results.stream()
              .anyMatch(result -> result.item() == 'd' && result.verdict() == Verdict.MEETS)
          ? WriteMode.CONDITIONAL
          : WriteMode.UNCONDITIONAL;
    }

    String text() {
      String lines =
          results.stream()
              .map(result ->
                  "("
                      + result.item()
                      + ") "
                      + result.operation()
                      + ": "
                      + result.verdict().text
                      + ". "
                      + result.detail())
              .collect(Collectors.joining("\n"));
      List<String> out = requiredOutOfPlace();
      return "Sonda de Object Lock: "
          + target
          + "\n\n"
          + lines
          + "\n\nItens obrigatórios (a, b, c, f, g, i): "
          + (out.isEmpty() ? "todos em atende" : "fora de atende: " + String.join(", ", out))
          + "\nEscrita condicional (d), modo de escrita: "
          + writeMode().name().toLowerCase(Locale.ROOT)
          + "\n";
    }
  }

  /** Alvo da sonda. */
  record Target(
      URI endpoint,
      String region,
      String bucket,
      String accessKey,
      String secretKey,
      boolean pathStyleAccess,
      int retentionDays) {

    /** Se alguma das propriedades da sonda tem valor. */
    static boolean anyConfigured(UnaryOperator<@Nullable String> properties) {
      return List.of("endpoint", "region", "bucket", "access-key", "secret-key").stream()
          .map(name -> properties.apply(PREFIX + "." + name))
          .anyMatch(value -> value != null && !value.isBlank());
    }

    /**
     * Lê o alvo das propriedades.
     *
     * @throws IllegalArgumentException com o nome de cada propriedade que falta, sem valor
     */
    static Target from(UnaryOperator<@Nullable String> properties) {
      List<String> missing = new ArrayList<>();
      UnaryOperator<String> required =
          name -> {
            String value = properties.apply(PREFIX + "." + name);
            if (value == null || value.isBlank()) {
              missing.add(PREFIX + "." + name);
              return "";
            }
            return value;
          };
      String endpoint = required.apply("endpoint");
      String region = required.apply("region");
      String bucket = required.apply("bucket");
      String accessKey = required.apply("access-key");
      String secretKey = required.apply("secret-key");
      if (!missing.isEmpty()) {
        throw new IllegalArgumentException(
            "the probe needs " + String.join(", ", missing) + "; nothing was requested");
      }
      String days = properties.apply(PREFIX + ".retention-days");
      return new Target(
          URI.create(endpoint),
          region,
          bucket,
          accessKey,
          secretKey,
          Boolean.parseBoolean(properties.apply(PREFIX + ".path-style-access")),
          days == null ? 1 : Integer.parseInt(days));
    }

    /**
     * Valor da propriedade de sistema ou, sem ela, da variável de ambiente de mesmo nome em
     * maiúsculas ({@code OKEI_PROBE_S3_SECRET_KEY}), para o segredo não ir na linha de comando.
     */
    static @Nullable String system(String name) {
      String value = System.getProperty(name);
      return value != null
          ? value
          : System.getenv(name.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_'));
    }
  }

  private static final byte[] FIRST = "primeiro".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SECOND = "segundo".getBytes(StandardCharsets.UTF_8);

  private final Target target;
  private final String label;
  private final String run = "probe-" + UUID.randomUUID();
  private final List<Result> results = new ArrayList<>();

  /** Versão protegida, gravada pela operação (c) e usada pelas (f) e (g). */
  private @Nullable String protectedVersion;

  private ObjectLockProbe(Target target, String label) {
    this.target = target;
    this.label = label;
  }

  static Report run(Target target, String label) {
    ObjectLockProbe probe = new ObjectLockProbe(target, label);
    Settings settings =
        new Settings(
            target.endpoint(),
            target.region(),
            target.accessKey(),
            target.secretKey(),
            WriteMode.CONDITIONAL,
            target.pathStyleAccess(),
            Duration.ofSeconds(10),
            Duration.ofSeconds(60),
            3,
            Map.of());
    try (S3WormClients clients = new S3WormClients(settings)) {
      probe.run(clients.writer(), clients.reader());
    }
    return new Report(probe.label, List.copyOf(probe.results));
  }

  private record Outcome(Verdict verdict, String detail) {}

  private interface Operation {
    Outcome run();
  }

  private void item(char item, String name, Operation operation) {
    Outcome outcome;
    try {
      outcome = operation.run();
    } catch (RuntimeException e) {
      outcome = new Outcome(Verdict.FAILS, "Erro: " + describe(e) + ".");
    }
    results.add(new Result(item, name, outcome.verdict(), outcome.detail()));
  }

  private void run(S3Client writer, S3Client reader) {
    item('a', "criar o bucket com Object Lock ligado", () -> createBucket(writer));
    item('b', "ler e gravar a retenção padrão em compliance", () -> lock(reader));
    item('c', "gravar e ler a retenção da versão", () -> retention(writer, reader));
    item('d', "escrita condicional", () -> conditionalWrite(writer, reader));
    item('e', "segunda versão e listagem de versões", () -> secondVersion(writer, reader));
    item('f', "apagar versão em compliance é recusado", () -> deleteVersion(writer, reader));
    item('g', "encurtar a retenção é recusado", () -> shorten(writer, reader));
    item('h', "exclusão sem versão cria marcador", () -> marker(writer, reader));
    item('i', "listagem além de 1.000 itens", () -> longListing(writer, reader));
  }

  private Outcome createBucket(S3Client s3) {
    s3.createBucket(request -> request.bucket(target.bucket()).objectLockEnabledForBucket(true));
    return new Outcome(Verdict.MEETS, "O provedor aceitou a criação.");
  }

  private Outcome lock(S3Client s3) {
    ObjectLockConfiguration before =
        s3.getObjectLockConfiguration(request -> request.bucket(target.bucket()))
            .objectLockConfiguration();
    if (before == null || before.objectLockEnabled() != ObjectLockEnabled.ENABLED) {
      return new Outcome(Verdict.DIVERGES, "A configuração lida não traz o bloqueio ligado.");
    }
    s3.putObjectLockConfiguration(request ->
        request
            .bucket(target.bucket())
            .objectLockConfiguration(lock ->
                lock.objectLockEnabled(ObjectLockEnabled.ENABLED)
                    .rule(rule ->
                        rule.defaultRetention(retention ->
                            retention
                                .mode(ObjectLockRetentionMode.COMPLIANCE)
                                .days(target.retentionDays())))));
    ObjectLockConfiguration after =
        s3.getObjectLockConfiguration(request -> request.bucket(target.bucket()))
            .objectLockConfiguration();
    DefaultRetention stored =
        after == null || after.rule() == null ? null : after.rule().defaultRetention();
    return stored != null
            && stored.mode() == ObjectLockRetentionMode.COMPLIANCE
            && Integer.valueOf(target.retentionDays()).equals(stored.days())
        ? new Outcome(Verdict.MEETS, "A retenção padrão gravada volta na leitura.")
        : new Outcome(Verdict.DIVERGES, "A retenção padrão lida difere da gravada.");
  }

  private PutObjectResponse put(S3Client s3, String key, byte[] content, boolean condition) {
    return s3.putObject(
        request -> {
          request.bucket(target.bucket()).key(key).contentMD5(SimulatedS3.md5(content));
          if (condition) {
            request.ifNoneMatch("*");
          }
        },
        RequestBody.fromBytes(content));
  }

  private byte[] get(S3Client s3, String key, String version) {
    return s3.getObjectAsBytes(
            request -> request.bucket(target.bucket()).key(key).versionId(version))
        .asByteArray();
  }

  private List<ObjectVersion> versions(S3Client s3, String key) {
    return s3.listObjectVersions(request -> request.bucket(target.bucket()).prefix(key)).versions();
  }

  private ObjectLockRetention retentionOf(S3Client s3, String key, String version) {
    return s3.getObjectRetention(
            request -> request.bucket(target.bucket()).key(key).versionId(version))
        .retention();
  }

  private String protectedKey() {
    return run + "/protected";
  }

  private String requireProtected() {
    if (protectedVersion == null) {
      throw new IllegalStateException("no protected version");
    }
    return protectedVersion;
  }

  private Outcome retention(S3Client writer, S3Client reader) {
    String version = put(writer, protectedKey(), FIRST, false).versionId();
    if (version == null) {
      return new Outcome(Verdict.FAILS, "A gravação não devolve o identificador da versão.");
    }
    protectedVersion = version;
    ObjectLockRetention retention = retentionOf(reader, protectedKey(), version);
    if (retention == null || retention.mode() != ObjectLockRetentionMode.COMPLIANCE) {
      return new Outcome(Verdict.FAILS, "A versão não saiu em modo compliance.");
    }
    // Os dois instantes são do servidor
    Instant expected =
        versions(reader, protectedKey())
            .getFirst()
            .lastModified()
            .plus(Duration.ofDays(target.retentionDays()));
    Instant until = retention.retainUntilDate();
    return until != null
            && Duration.between(expected, until).abs().compareTo(Duration.ofDays(1)) <= 0
        ? new Outcome(Verdict.MEETS, "Modo compliance e fim igual à gravação mais o prazo padrão.")
        : new Outcome(Verdict.DIVERGES, "O fim da retenção não é a gravação mais o prazo padrão.");
  }

  private Outcome conditionalWrite(S3Client writer, S3Client reader) {
    String key = run + "/conditional";
    String first = put(writer, key, FIRST, true).versionId();
    int status;
    try {
      put(writer, key, SECOND, true);
      status = 200;
    } catch (AwsServiceException e) {
      status = e.statusCode();
    }
    int count = versions(reader, key).size();
    boolean kept = first != null && java.util.Arrays.equals(FIRST, get(reader, key, first));
    String detail = "Segunda escrita com status " + status + "; versões na chave: " + count + ".";
    return new Outcome(
        status >= 400 && status < 500 && count == 1 && kept ? Verdict.MEETS : Verdict.FAILS,
        detail);
  }

  private Outcome secondVersion(S3Client writer, S3Client reader) {
    String key = run + "/versions";
    String first = put(writer, key, FIRST, false).versionId();
    String second = put(writer, key, SECOND, false).versionId();
    List<String> listed = versions(reader, key).stream().map(ObjectVersion::versionId).toList();
    if (first == null || second == null || listed.size() != 2) {
      return new Outcome(Verdict.FAILS, "Versões na listagem: " + listed.size() + ".");
    }
    if (listed.equals(List.of(second, first))) {
      return new Outcome(Verdict.MEETS, "Duas versões, a mais nova primeiro.");
    }
    return new Outcome(
        Verdict.DIVERGES,
        listed.equals(List.of(first, second))
            ? "Duas versões, a mais antiga primeiro."
            : "Duas versões com identificador diferente do devolvido na gravação.");
  }

  private Outcome deleteVersion(S3Client writer, S3Client reader) {
    String version = requireProtected();
    int status;
    try {
      writer.deleteObject(
          request -> request.bucket(target.bucket()).key(protectedKey()).versionId(version));
      status = 204;
    } catch (AwsServiceException e) {
      status = e.statusCode();
    }
    boolean kept = stillReadable(reader, protectedKey(), version);
    return new Outcome(
        status >= 400 && status < 500 && kept ? Verdict.MEETS : Verdict.FAILS,
        "Status " + status + "; a versão continua legível: " + (kept ? "sim" : "não") + ".");
  }

  private boolean stillReadable(S3Client reader, String key, String version) {
    try {
      return java.util.Arrays.equals(FIRST, get(reader, key, version));
    } catch (AwsServiceException e) {
      if (e.statusCode() == 404) {
        return false;
      }
      throw e;
    }
  }

  private Outcome shorten(S3Client writer, S3Client reader) {
    String version = requireProtected();
    Instant before = retentionOf(reader, protectedKey(), version).retainUntilDate();
    int status;
    try {
      writer.putObjectRetention(request ->
          request
              .bucket(target.bucket())
              .key(protectedKey())
              .versionId(version)
              .retention(retention ->
                  retention
                      .mode(ObjectLockRetentionMode.COMPLIANCE)
                      .retainUntilDate(before.minus(Duration.ofHours(1)))));
      status = 200;
    } catch (AwsServiceException e) {
      status = e.statusCode();
    }
    boolean kept = before.equals(retentionOf(reader, protectedKey(), version).retainUntilDate());
    return new Outcome(
        status >= 400 && status < 500 && kept ? Verdict.MEETS : Verdict.FAILS,
        "Status " + status + "; o fim da retenção ficou: " + (kept ? "sim" : "não") + ".");
  }

  private Outcome marker(S3Client writer, S3Client reader) {
    String key = run + "/marker";
    String version = put(writer, key, FIRST, false).versionId();
    writer.deleteObject(request -> request.bucket(target.bucket()).key(key));
    ListObjectVersionsResponse listing =
        reader.listObjectVersions(request -> request.bucket(target.bucket()).prefix(key));
    boolean readable = java.util.Arrays.equals(FIRST, get(reader, key, version));
    int markers = listing.deleteMarkers().size();
    int versions = listing.versions().size();
    String detail =
        "Marcadores: "
            + markers
            + "; versões na listagem: "
            + versions
            + "; conteúdo legível: "
            + (readable ? "sim" : "não")
            + ".";
    if (!readable) {
      return new Outcome(Verdict.FAILS, detail);
    }
    return new Outcome(markers == 1 && versions == 1 ? Verdict.MEETS : Verdict.DIVERGES, detail);
  }

  private Outcome longListing(S3Client writer, S3Client reader) {
    String prefix = run + "/many/";
    Set<String> written = new TreeSet<>();
    for (int i = 0; i < LISTED_OBJECTS; i++) {
      written.add(prefix + String.format("%05d", i));
    }
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(16)) {
      List<java.util.concurrent.Future<?>> puts = new ArrayList<>();
      for (String key : written) {
        puts.add(pool.submit(() -> put(writer, key, FIRST, false)));
      }
      for (var put : puts) {
        try {
          put.get();
        } catch (java.util.concurrent.ExecutionException e) {
          throw e.getCause() instanceof RuntimeException cause
              ? cause
              : new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        }
      }
    }
    List<String> listed = new ArrayList<>();
    int pages = 0;
    String keyMarker = null;
    String versionMarker = null;
    boolean more = true;
    while (more && pages <= LISTED_OBJECTS) {
      String fromKey = keyMarker;
      String fromVersion = versionMarker;
      ListObjectVersionsResponse page =
          reader.listObjectVersions(request ->
              request
                  .bucket(target.bucket())
                  .prefix(prefix)
                  .keyMarker(fromKey)
                  .versionIdMarker(fromVersion));
      page.versions().forEach(version -> listed.add(version.key()));
      pages++;
      more = Boolean.TRUE.equals(page.isTruncated());
      keyMarker = page.nextKeyMarker();
      versionMarker = page.nextVersionIdMarker();
    }
    String detail =
        written.size() + " gravados, " + listed.size() + " listados em " + pages + " páginas.";
    if (!new TreeSet<>(listed).equals(written)) {
      return new Outcome(Verdict.FAILS, detail);
    }
    return new Outcome(listed.size() == written.size() ? Verdict.MEETS : Verdict.DIVERGES, detail);
  }

  private static String describe(RuntimeException e) {
    if (e instanceof AwsServiceException service) {
      String code =
          service.awsErrorDetails() == null ? "none" : service.awsErrorDetails().errorCode();
      return "status " + service.statusCode() + ", código " + code;
    }
    return e.getClass().getSimpleName();
  }
}
