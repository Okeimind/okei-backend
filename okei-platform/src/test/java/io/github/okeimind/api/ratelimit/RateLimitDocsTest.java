package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import io.github.okeimind.shared.PublicRouteClass;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * O que o guia docs/dev/rate-limit.md precisa declarar sobre os tetos da tabela e a métrica.
 * Confere termos-chave na seção certa, sem fixar a frase.
 */
class RateLimitDocsTest {

  private static String guide;

  @BeforeAll
  static void readGuide() throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    guide =
        Files.readString(
            module.toAbsolutePath().getParent().resolve("docs/dev/rate-limit.md"),
            StandardCharsets.UTF_8);
  }

  @Test
  void newKeyCeilingIsDeclaredPerMinuteAndPerInstance() {
    assertThat(section("## Teto de linhas novas por endereço"))
        .contains("`max-new-buckets-per-minute.ipv4` (1.000)")
        .contains("`max-new-buckets-per-minute.ipv6` (1.000)")
        .contains("contas separadas")
        .contains("cada instância")
        .contains("por classe")
        .contains("`result=local_full`")
        .contains("K vezes o teto");
  }

  @Test
  void theBucketOfTheBlockIsDeclaredWithItsFactorItsCeilingAndItsMemory() {
    AddressRateLimitProperties defaults = AddressRateLimitPropertiesTest.bound(Map.of());
    int factor = defaults.prefixBucketFactor();
    String section = section("## Balde por bloco `/48` do IPv6");

    assertThat(section)
        .contains("toda requisição IPv6 precisa de duas fichas")
        .contains("gasta de um balde local da rede, com a cota da classe, além da ficha do bloco")
        .contains("O balde que não tem lugar no mapa dele é trocado pelo destino da classe")
        .contains("Sem lugar em nenhum dos dois, vale só o destino")
        .contains("a da rede contada até o tempo de uma ficha dela")
        .contains("No modo degradado")
        .contains("A recusa de um balde não gasta a ficha do outro")
        .contains("sem consultar o banco")
        .contains("Um banco lento não esvazia o bloco sozinho")
        .contains("a maior das duas esperas")
        .contains("`okei.ratelimit.prefix-bucket-factor` (" + factor + ") vezes a cota da classe")
        .contains("operadora móvel")
        .contains("`prefix-bucket-max-keys` (10.000 por classe e por instância)")
        .contains("ocupa 2 MB (196 bytes por bloco")
        .contains("`result=prefix_bucket`")
        .contains("`result=prefix_refused`")
        .contains("`result=prefix_full`")
        .contains("`okei.ratelimit.prefix_networks`")
        .contains("os primeiros " + thousands(PrefixNetworks.MAX_BLOCKS) + " blocos")
        .contains(
            "acima de 60 bilhões por minuto, uma ficha por nanossegundo, a aplicação não sobe")
        .contains("O bloco é sempre o `/48`, qualquer que seja o `okei.ratelimit.ipv6-prefix`")
        .contains(
            "Com 48 ou menos nessa propriedade, a rede contém o bloco inteiro, e o balde dela, com"
                + " uma cota da classe, recusa antes do balde do bloco");
    for (PublicRouteClass each : PublicRouteClass.values()) {
      long perMinute = defaults.policyOf(each).perMinute();
      assertThat(section).contains("| " + perMinute + " | " + factor * perMinute + " |");
    }
    assertThat(AddressRateLimitProperties.DEFAULT_PREFIX_BUCKET_MAX_KEYS).isEqualTo(10_000);
  }

  /** O volume que mantém o mapa cheio sai dos padrões: todos os blocos, no ritmo em que enchem. */
  @Test
  void theVolumeThatKeepsTheMapFullFollowsTheDefaults() {
    AddressRateLimitProperties defaults = AddressRateLimitPropertiesTest.bound(Map.of());
    String section = section("### O que o balde do bloco não resolve");

    assertThat(section)
        .contains("cerca de " + volume(defaults, PublicRouteClass.SIGN) + " mil requisições por")
        .contains(volume(defaults, PublicRouteClass.VALIDATE_BY_CODE) + " mil no validador por")
        .contains(volume(defaults, PublicRouteClass.VALIDATE_BY_FILE) + " mil no envio de arquivo")
        .contains(
            "cerca de "
                + localVolume(defaults, PublicRouteClass.SIGN)
                + " requisições aprovadas por segundo em cada instância em assinar, na troca do"
                + " token e nas falhas de autenticação")
        .contains(
            localVolume(defaults, PublicRouteClass.VALIDATE_BY_CODE) + " no validador por código")
        .contains(localVolume(defaults, PublicRouteClass.VALIDATE_BY_FILE) + " no envio de arquivo")
        .contains(
            "com 6 instâncias e 100.000 redes com linha, são cerca de "
                + volumeWithRows(defaults, PublicRouteClass.SIGN)
                + " requisições por segundo em cada instância em assinar e "
                + volumeWithRows(defaults, PublicRouteClass.VALIDATE_BY_FILE)
                + " no envio de arquivo");
    assertThat(localVolume(defaults, PublicRouteClass.TOKEN_AND_OTP))
        .isEqualTo(localVolume(defaults, PublicRouteClass.SIGN));
    AddressRateLimitProperties.IpFailures failures = defaults.authFailures().perIp();
    assertThat(failures.perMinute())
        .isEqualTo(defaults.policyOf(PublicRouteClass.SIGN).perMinute());
    assertThat(failures.localMaxKeys()).isEqualTo(defaults.localMaxKeysOf(PublicRouteClass.SIGN));
  }

  /** O volume que mantém cheio o mapa dos baldes locais só com redes sem linha. */
  private static String localVolume(
      AddressRateLimitProperties defaults, PublicRouteClass routeClass) {
    long perMinute = defaults.policyOf(routeClass).perMinute();
    return thousands((int) (perMinute * defaults.localMaxKeysOf(routeClass) / 60));
  }

  /**
   * O mesmo por instância, em centenas, com seis instâncias e redes com linha: por minuto, cada
   * rede gasta a cota no banco, e cada uma das outras instâncias precisa ver o saldo zero.
   */
  private static String volumeWithRows(
      AddressRateLimitProperties defaults, PublicRouteClass routeClass) {
    int instances = 6;
    long perMinute = defaults.policyOf(routeClass).perMinute() + instances - 1;
    double perSecond = (double) perMinute * defaults.localMaxKeysOf(routeClass) / 60 / instances;
    return thousands((int) Math.round(perSecond / 100) * 100);
  }

  private static long volume(AddressRateLimitProperties defaults, PublicRouteClass routeClass) {
    long perMinute = defaults.policyOf(routeClass).perMinute() * defaults.prefixBucketFactor();
    return perMinute * defaults.prefixBucketMaxKeysOf(routeClass) / 60 / 1_000;
  }

  private static String thousands(int number) {
    return String.format(Locale.GERMANY, "%,d", number);
  }

  /**
   * O bloco sem lugar tem resultado próprio, e com os dois mapas cheios a requisição conta nos
   * dois.
   */
  @Test
  void theBlockWithoutRoomHasItsOwnResult() {
    assertThat(guide)
        .contains(
            "cujo bloco `/48` ficou sem lugar no mapa de blocos conta com `result=prefix_full`, e"
                + " também com `local_full` se a rede sem linha não coube no mapa local")
        .doesNotContain("e não com `local_full`");
  }

  /** Sem o banco e sem lugar no mapa local, nem a rede com linha tem o balde dela. */
  @Test
  void theDestinationOfANetworkWithARowInTheDegradedModeIsDeclared() {
    assertThat(guide)
        .contains(
            "Com o banco fora do ar e o mapa local no teto, a rede que já tem linha tem o mesmo"
                + " destino da chave nova")
        .contains(
            "no IPv6, a ficha do bloco `/48` continua sendo exigida se o bloco tem lugar no mapa"
                + " dele. Sem lugar também para o bloco, vale só o destino da classe");
  }

  /** O que sobra de um ataque em IPv6 fica escrito, com quem protege. */
  @Test
  void whatTheBucketOfTheBlockDoesNotSolveIsDeclared() {
    assertThat(section("### O que o balde do bloco não resolve"))
        .contains("Quem divide o `/48` com o atacante divide o balde")
        .contains("também em assinar")
        .contains("também com linha, depois de o bloco gastar 64 vezes a cota da classe")
        .contains("Quem tem muitos `/48` tem um balde em cada um, e pode encher o mapa")
        .contains("só com o balde dela, sem o limite do bloco")
        .contains("Esses números são contas com os valores padrão, e não medidas")
        .contains("O alerta sobre `result=prefix_full` fica com a operação")
        .contains(
            "64 redes diferentes, cada uma com a cota da classe, bastam para esvaziar o bloco")
        .contains("Em assinar e na troca do token sobra então só o balde do bloco")
        .contains("`result=local_full`")
        .contains("Cada instância tem os seus mapas")
        .contains("a rede sem linha, a K vezes a cota da classe")
        .contains(
            "Contra esse volume, muitos `/48` e com muitas instâncias, a proteção é a de borda");
    assertThat(section("## Teto de linhas novas por endereço")).contains("a proteção é a de borda");
  }

  @Test
  void expiredRowsAreDeletedByAnotherJob() {
    assertThat(section("## Teto de linhas novas por endereço"))
        .contains("linhas vencidas são apagadas por outro job");
  }

  @Test
  void keyIdLimitIsDeclaredApproximateInTheDegradedMode() {
    assertThat(section("## Falhas de autenticação"))
        .contains("O limite do `key_id` é aproximado no modo degradado")
        .contains("(K + 1) × 30");
  }

  /** O limite com o banco lento, para mais e para menos. */
  @Test
  void degradedModeDeclaresItsLimitAndTheExtraRefusal() {
    assertThat(section("### Limite do modo degradado"))
        .contains("(K + 1) × capacidade")
        .contains("200 aprovações com uma instância e 300 com duas")
        .contains("recusa a mais é aceita")
        .contains("`Retry-After`");
    assertThat(guide).doesNotContain("a capacidade vezes o número de instâncias");
  }

  @Test
  void keyIdCeilingIsDeclaredApproximateAcrossInstances() {
    assertThat(section("### Teto de baldes por `key_id`"))
        .contains("(100.000)")
        .contains("Com várias instâncias, o teto é aproximado")
        .contains("`okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute` (1.000)")
        .contains("até 1.000 linhas por instância além da que conta")
        .contains("`okei.api.rate-limit.pool-size` menos 1");
  }

  /** A soma dos pools de uma instância é a dos tamanhos que a aplicação usa. */
  @Test
  void connectionsOfAnInstanceAreTheSumOfItsPools() throws IOException {
    PropertySource<?> api = resource("application-api.yml");
    PropertySource<?> common = resource("application.yml");
    for (PropertySource<?> source : List.of(api, common)) {
      assertThat(source.getProperty("spring.datasource.hikari.maximum-pool-size")).isNull();
      assertThat(source.getProperty("okei.api.rate-limit.pool-size")).isNull();
      assertThat(source.getProperty("okei.api.rate-limit.pool-minimum-idle")).isNull();
    }
    HikariConfig defaults = new HikariConfig();
    defaults.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/none");
    defaults.validate();
    int business = defaults.getMaximumPoolSize();
    assertThat(defaults.getMinimumIdle()).isEqualTo(business);
    RateLimitProperties limits =
        new Binder(new MapConfigurationPropertySource(Map.of()))
            .bindOrCreate("okei.api.rate-limit", RateLimitProperties.class);
    int limiter = limits.poolSize();
    int limiterIdle = limits.poolMinimumIdle();
    int keystore =
        (int)
            Objects.requireNonNull(
                resource("application-keystore.yml")
                    .getProperty("okei.keystore.datasource.maximum-pool-size"));

    assertThat(section("### Conexões por instância"))
        .contains("abre até " + (business + limiter + keystore) + " conexões")
        .contains("No banco principal são até " + (business + limiter) + " por instância")
        .contains("e " + (business + limiterIdle) + " com ela parada")
        .contains("`app_api` | " + business + ", o padrão do HikariCP | " + business + " |")
        .contains("`app_api` | " + limiter + " | " + limiterIdle + " |")
        .contains("`ks_app` | " + keystore + " | " + keystore + " |")
        .contains("`max_connections = 100`");
    assertThat(section("## Pool e executor próprios"))
        .contains("`okei.api.rate-limit.pool-minimum-idle` (padrão " + limiterIdle + ")");
    assertThat(section("## Propriedades"))
        .contains("| `okei.api.rate-limit.pool-minimum-idle` | `" + limiterIdle + "` |");
  }

  private static PropertySource<?> resource(String name) throws IOException {
    return new YamlPropertySourceLoader().load(name, new ClassPathResource(name)).getFirst();
  }

  @Test
  void everyDecisionResultIsInTheClosedListOfTheGuide() {
    String list =
        guide
            .lines()
            .filter(line -> line.contains("`okei.ratelimit.decision`"))
            .filter(line -> line.contains("lista fechada"))
            .findFirst()
            .orElseThrow();

    assertThat(list).contains("`queue_full`", "`table_full`", "`local_full`");
    for (RateLimitSignals.DecisionResult each : RateLimitSignals.DecisionResult.values()) {
      assertThat(list).contains("`" + each.label() + "`");
    }
  }

  /** O texto entre o título {@code heading} e o próximo título, de qualquer nível. */
  private static String section(String heading) {
    int start = guide.indexOf("\n" + heading + "\n");
    assertThat(start).as("section %s", heading).isNotNegative();
    int end = guide.indexOf("\n#", start + heading.length() + 1);
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }
}
