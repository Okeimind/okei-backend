package io.github.okeimind.shared.adapters.worm;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração da WORM do provedor ({@code okei.worm.provider.*}). Endereço, credencial, buckets e
 * modo de escrita não têm valor padrão. Endereço e modo de escrita ficam como texto e são lidos em
 * {@link #requireComplete}, para que nenhuma mensagem de erro repita o valor configurado.
 *
 * @param endpoint endereço da API S3 do provedor
 * @param region região usada na assinatura das requisições
 * @param accessKey chave de acesso da identidade que grava na WORM
 * @param secretKey segredo da chave de acesso
 * @param writeMode {@code conditional} ou {@code unconditional} ({@link WriteMode})
 * @param pathStyleAccess endereça o bucket no caminho da URL em vez do nome do host
 * @param connectTimeout prazo para abrir a conexão
 * @param readTimeout prazo de cada tentativa depois de aberta a conexão, até o fim da resposta
 * @param readAttempts tentativas de cada leitura, listagem e consulta; a gravação tem sempre uma
 * @param production bucket do ambiente {@code production}
 * @param sandbox bucket do ambiente {@code sandbox}
 */
@ConfigurationProperties(S3WormProperties.PREFIX)
public record S3WormProperties(
    @Nullable String endpoint,
    @Nullable String region,
    @Nullable String accessKey,
    @Nullable String secretKey,
    @Nullable String writeMode,
    @DefaultValue("false") boolean pathStyleAccess,
    @DefaultValue("5s") Duration connectTimeout,
    @DefaultValue("20s") Duration readTimeout,
    @DefaultValue("3") int readAttempts,
    @Nullable Bucket production,
    @Nullable Bucket sandbox) {

  public static final String PREFIX = "okei.worm.provider";

  static final String ENDPOINT = PREFIX + ".endpoint";
  static final String REGION = PREFIX + ".region";
  static final String ACCESS_KEY = PREFIX + ".access-key";
  static final String SECRET_KEY = PREFIX + ".secret-key";
  static final String WRITE_MODE = PREFIX + ".write-mode";
  static final String PRODUCTION_BUCKET = PREFIX + ".production.bucket";
  static final String SANDBOX_BUCKET = PREFIX + ".sandbox.bucket";

  /** Propriedades sem valor padrão; faltando qualquer uma, a subida é recusada. */
  static final List<String> REQUIRED =
      List.of(
          ENDPOINT, REGION, ACCESS_KEY, SECRET_KEY, PRODUCTION_BUCKET, SANDBOX_BUCKET, WRITE_MODE);

  private static final int MAX_READ_ATTEMPTS = 10;

  /**
   * Bucket da WORM de um ambiente.
   *
   * @param bucket nome do bucket
   */
  public record Bucket(@Nullable String bucket) {}

  /** Se a gravação leva a condição de só gravar se a chave não existir. */
  enum WriteMode {
    /** Com a condição ({@code If-None-Match: *}): o provedor recusa a chave que já existe. */
    CONDITIONAL,
    /** Sem a condição, para o provedor que não a atende: duas gravações juntas criam versão. */
    UNCONDITIONAL
  }

  /** Configuração completa e conferida. */
  record Settings(
      URI endpoint,
      String region,
      String accessKey,
      String secretKey,
      WriteMode writeMode,
      boolean pathStyleAccess,
      Duration connectTimeout,
      Duration readTimeout,
      int readAttempts,
      Map<String, String> buckets) {

    @Override
    public String toString() {
      return "S3WormProperties.Settings[(hidden)]";
    }
  }

  /**
   * Confere a configuração.
   *
   * @throws IllegalStateException com o nome de cada propriedade que falta ou não vale, sem valor
   */
  Settings requireComplete() {
    Map<String, @Nullable String> values = new LinkedHashMap<>();
    values.put(ENDPOINT, endpoint);
    values.put(REGION, region);
    values.put(ACCESS_KEY, accessKey);
    values.put(SECRET_KEY, secretKey);
    values.put(PRODUCTION_BUCKET, production == null ? null : production.bucket());
    values.put(SANDBOX_BUCKET, sandbox == null ? null : sandbox.bucket());
    values.put(WRITE_MODE, writeMode);
    List<String> missing = new ArrayList<>();
    values.forEach((name, value) -> {
      if (value == null || value.isBlank()) {
        missing.add(name);
      }
    });
    if (!missing.isEmpty()) {
      throw new IllegalStateException(
          "Refusing to start: the WORM provider configuration is incomplete; configure "
              + String.join(" and ", missing));
    }
    if (values.get(PRODUCTION_BUCKET).equals(values.get(SANDBOX_BUCKET))) {
      throw refused(PRODUCTION_BUCKET + " and " + SANDBOX_BUCKET + " must name different buckets");
    }
    requireAtLeastOneMillisecond(connectTimeout, PREFIX + ".connect-timeout");
    requireAtLeastOneMillisecond(readTimeout, PREFIX + ".read-timeout");
    if (readAttempts < 1 || readAttempts > MAX_READ_ATTEMPTS) {
      throw refused(PREFIX + ".read-attempts must be between 1 and " + MAX_READ_ATTEMPTS);
    }
    Map<String, String> buckets = new LinkedHashMap<>();
    buckets.put("production", values.get(PRODUCTION_BUCKET));
    buckets.put("sandbox", values.get(SANDBOX_BUCKET));
    return new Settings(
        parseEndpoint(values.get(ENDPOINT)),
        values.get(REGION),
        values.get(ACCESS_KEY),
        values.get(SECRET_KEY),
        parseWriteMode(values.get(WRITE_MODE)),
        pathStyleAccess,
        connectTimeout,
        readTimeout,
        readAttempts,
        buckets);
  }

  private static URI parseEndpoint(String value) {
    try {
      URI uri = new URI(value);
      if (uri.getHost() != null
          && ("https".equalsIgnoreCase(uri.getScheme())
              || "http".equalsIgnoreCase(uri.getScheme()))) {
        return uri;
      }
    } catch (URISyntaxException e) {
      // a causa repete o valor; fica só o nome da propriedade
    }
    throw refused(ENDPOINT + " must be an absolute http or https URL");
  }

  private static WriteMode parseWriteMode(String value) {
    for (WriteMode mode : WriteMode.values()) {
      if (mode.name().toLowerCase(Locale.ROOT).equals(value.strip())) {
        return mode;
      }
    }
    throw refused(WRITE_MODE + " must be conditional or unconditional");
  }

  /** Abaixo de um milissegundo, o prazo viraria zero no cliente HTTP, que significa sem prazo. */
  private static void requireAtLeastOneMillisecond(@Nullable Duration value, String name) {
    if (value == null || value.compareTo(Duration.ofMillis(1)) < 0) {
      throw refused(name + " must be at least 1 millisecond");
    }
  }

  private static IllegalStateException refused(String reason) {
    return new IllegalStateException("Refusing to start: " + reason);
  }

  /** Sem nenhum valor. */
  @Override
  public String toString() {
    return "S3WormProperties[(hidden)]";
  }
}
