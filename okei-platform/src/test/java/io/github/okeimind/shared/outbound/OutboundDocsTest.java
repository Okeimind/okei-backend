package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/outbound-http.md} e dos textos que apontam para ele, na
 * seção certa, sem fixar a frase. As listas esperadas ficam fixas aqui.
 */
class OutboundDocsTest {

  private static final Pattern NAMED_PROVIDER =
      Pattern.compile(
          "\\b(alibaba|amazon|aws|azure|backblaze|cloudflare|digitalocean|google|hetzner|ibm"
              + "|linode|magalu|oracle|ovh|scaleway|vultr|wasabi)\\b",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern INTERNAL_REFERENCE =
      Pattern.compile("\\b(FR|NFR|CON|DP|CRIT|ARCH|OQ|ADR|OKEI)-?\\d|\\bstor(y|ies)\\b");

  private static String guide;
  private static String tsa;
  private static String local;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    guide = read("docs/dev/outbound-http.md");
    tsa = read("docs/dev/tsa.md");
    local = read("docs/dev/ambiente-local.md");
    readme = read("README.md");
  }

  private static String read(String path) throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve(path), StandardCharsets.UTF_8);
  }

  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void addressPolicyListsEveryRange() {
    assertThat(section(guide, "Política de endereços"))
        .contains(
            "`0.0.0.0/8`",
            "`10.0.0.0/8`",
            "`100.64.0.0/10`",
            "`127.0.0.0/8`",
            "`169.254.0.0/16`",
            "`172.16.0.0/12`",
            "`192.0.0.0/24`",
            "`192.0.2.0/24`",
            "`192.88.99.0/24`",
            "`192.168.0.0/16`",
            "`198.18.0.0/15`",
            "`198.51.100.0/24`",
            "`203.0.113.0/24`",
            "`224.0.0.0/4`",
            "`240.0.0.0/4`",
            "`168.63.129.16`")
        .contains("só o unicast global, `2000::/3`")
        .contains("`2001::/23`", "`2001:db8::/32`", "`3fff::/20`", "`2002::/16`", "`2001::/32`")
        .contains(
            "`::`",
            "`::1`",
            "`fc00::/7`",
            "`fe80::/10`",
            "`fec0::/10`",
            "`ff00::/8`",
            "`100::/64`",
            "`5f00::/16`",
            "`64:ff9b:1::/48`",
            "`::/96`",
            "`::ffff:0:0/96`",
            "`::ffff:0:0:0/96`",
            "`64:ff9b::/96`")
        .contains("`169.254.169.254`", "`100.100.100.200`", "`192.0.0.192`", "`fd00:ec2::254`")
        .contains("egress");
  }

  @Test
  void urlReadingListsEveryReason() {
    assertThat(section(guide, "Leitura da URL"))
        .contains("`OutboundUrl`", "não consulta DNS", "`RefusedUrlException`")
        .contains(
            "`too_long`",
            "`illegal_character`",
            "`malformed`",
            "`user_info`",
            "`fragment`",
            "`scheme`",
            "`ip_literal`",
            "`reserved_name`",
            "`host`",
            "`port`");
  }

  @Test
  void resolutionAndConnection() {
    assertThat(section(guide, "Resolução e conexão"))
        .contains("`DnsResolver`", "a tentativa inteira falha", "`blocked_address`")
        .contains(
            "mais de 16 endereços",
            "sem outra consulta",
            "`Location` não é lido",
            "`Accept-Encoding`");
  }

  @Test
  void deadlineAndCeilingsWithTheDefaults() {
    assertThat(section(guide, "Prazo e tetos"))
        .contains(
            "| `okei.outbound.attempt-timeout` | `10s` |",
            "| `okei.outbound.connect-timeout` | `3s` |",
            "| `okei.outbound.max-response-size` | `64KB` |",
            "| `okei.outbound.max-header-size` | `16KB` |",
            "| `okei.outbound.max-headers` | `100` |",
            "| `okei.outbound.max-url-length` | `2048` |",
            "| `okei.outbound.ports` | `443` |",
            "| `okei.outbound.allow-loopback` | `false` |")
        .contains("sem descompressão");
  }

  @Test
  void eachUseHasItsOwnResources() {
    assertThat(section(guide, "Uma instância por uso"))
        .contains(
            "| Consultas de DNS simultâneas | `okei.outbound.max-lookups` | `okei.tsa.max-lookups` |")
        .contains(
            "| Conexões abertas | `okei.outbound.max-connections` | `okei.tsa.max-connections` |")
        .contains(
            "| `okei.outbound.attempt-timeout` | `10s` | `10s` |",
            "| `okei.outbound.connect-timeout` | `3s` | `10s` |",
            "| `okei.tsa.connect-timeout` | `5s` | `10s` |",
            "| `okei.tsa.read-timeout` | `10s` | `30s` |",
            "| `okei.outbound.max-lookups` e `okei.tsa.max-lookups` | `32` | `64` |",
            "`okei.tsa.max-connections` | `128` | `256` |",
            "nenhum dos quatro prazos passa de 1 dia")
        .contains("| Portas | `okei.outbound.ports` | As das URLs configuradas da TSA |")
        .contains("não abre a mesma porta para integrador", "`readConfigured`", "`onPortsOf`");
    assertThat(tsa).contains("numa instância só dela").doesNotContain("numa porta de");
  }

  @Test
  void loopbackReleaseIsOnlyForTheLocalMode() {
    assertThat(section(guide, "Loopback no modo local"))
        .contains("`okei.outbound.allow-loopback=true`", "`127.0.0.0/8`", "`::1`")
        .contains("impede a subida em todos os papéis", "`application*.yml`");
    assertThat(section(guide, "Papéis")).contains("`worker`", "`seal`", "`api`", "`validator`");
  }

  @Test
  void buildRuleAndItsExceptions() {
    assertThat(section(guide, "Regra de build"))
        .contains("`OutboundClientRuleTest`", "`shared.outbound`", "por outras classes")
        .contains(
            "`files.adapters.s3.S3StorageAdapter`",
            "`shared.adapters.worm.S3WormClients`",
            "endpoint fixo de configuração")
        .contains(
            "`NativeHTTPDataLoader`",
            "`CommonCertificateVerifier()`",
            "`DefaultAIASource()`",
            "`OnlineOCSPSource()`",
            "`OnlineCRLSource()`",
            "`OnlineTSPSource(url)`",
            "`UrlResource`",
            "`crtBuilder`")
        .contains("`new CommonCertificateVerifier(true)`", "`DataLoader` recebido")
        .contains("`DefaultResourceLoader`", "`DefaultDocumentAnalyzer`", "reflexão");
  }

  @Test
  void logAndMetricWithTheClosedLists() {
    assertThat(section(guide, "Log e métrica"))
        .contains("`okei.outbound.failures`", "`webhook`", "`tsa`")
        .contains(
            "`blocked_address`",
            "`redirect`",
            "`timeout`",
            "`response_too_large`",
            "`tls`",
            "`connect`",
            "`port`");
  }

  @Test
  void otherTextsPointToTheGuide() {
    assertThat(section(tsa, "Configuração"))
        .contains("`docs/dev/outbound-http.md`", "`okei.outbound.allow-loopback=true`")
        .contains("a tentativa inteira falha com `blocked_address`")
        .doesNotContain("GuardedDnsResolver");
    assertThat(section(local, "TSA e LCR")).contains("--okei.outbound.allow-loopback=true");
    assertThat(readme)
        .contains("`docs/dev/outbound-http.md`", "`OutboundClientRuleTest`")
        .contains("`--okei.outbound.allow-loopback=true`");
  }

  @Test
  void guideNamesNoProviderAndNoInternalReference() {
    assertThat(NAMED_PROVIDER.matcher(guide).results().map(m -> m.group())).isEmpty();
    assertThat(INTERNAL_REFERENCE.matcher(guide).results().map(m -> m.group())).isEmpty();
  }
}
