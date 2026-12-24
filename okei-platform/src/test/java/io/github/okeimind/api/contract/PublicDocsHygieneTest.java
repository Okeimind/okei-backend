package io.github.okeimind.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O contrato e o changelog são publicados: sem identificador interno, chave, token, e-mail ou
 * endereço real e sem travessão. A lista de termos proibidos fica com o {@code
 * scripts/scan-forbidden-terms.sh}, porque ela não está no repositório.
 */
class PublicDocsHygieneTest {

  @Test
  void theContractAndTheChangelogHaveOnlyPublicContent() throws IOException {
    assertThat(PublicDocs.problems(OpenApiContract.load().text())).isEmpty();
    assertThat(PublicDocs.problems(ContractRepository.realChangelog())).isEmpty();
  }

  /** Os identificadores são montados aqui para este arquivo não ter nenhum. */
  @ParameterizedTest
  @CsvSource({
    "OKEI, 4",
    "FR, 30",
    "NFR, 13",
    "CON, 2",
    "DP, 7",
    "ADR, 11",
    "OQ, 5",
    "ARCH, 001",
    "CRIT, 3"
  })
  void anInternalIdentifierFails(String prefix, String number) {
    assertThat(PublicDocs.problems("texto\nver " + prefix + "-" + number + " aqui"))
        .containsExactly("line 2: internal identifier");
  }

  @Test
  void theIdentifierWithoutTheHyphenFailsAndCommonWordsPass() {
    assertThat(PublicDocs.problems("ver " + "CRIT" + 3)).hasSize(1);
    assertThat(PublicDocs.problems("a API Okeimind, critério 3, ICON-1 e X-Request-Id")).isEmpty();
  }

  @Test
  void aKeyOrATokenFailsAndItsPrefixAlonePasses() {
    String key = "ak" + "_live_" + "abc";
    String token = jwtPart("{\"alg\":\"none\"}") + "." + jwtPart("{\"sub\":\"teste\"}") + ".";

    assertThat(PublicDocs.problems("chave " + key)).containsExactly("line 1: api key");
    assertThat(PublicDocs.problems("chave " + key.replace("live", "test")))
        .containsExactly("line 1: api key");
    assertThat(PublicDocs.problems("token " + token)).containsExactly("line 1: token");
    assertThat(PublicDocs.problems("o prefixo `ak_live_` e o `ak_test_`")).isEmpty();
  }

  private static String jwtPart(String json) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void anEmailOutsideTheFictitiousDomainsFails() {
    String real = "alguem" + "@" + "empresa.com.br";

    assertThat(PublicDocs.problems("contato " + real))
        .containsExactly("line 1: e-mail outside example.com and .test");
    assertThat(PublicDocs.problems("contato alguem" + "@" + "notexample.com")).hasSize(1);
    assertThat(PublicDocs.problems("a@example.com, b@mail.example.com e c@okei.test")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "10.0.0.1",
        "192.168.1.10:8080",
        "192.0.0.1",
        "10.1.2.3.",
        "fe80::1",
        "2001:2::1",
        "[fd00::1111]:443",
        "::ffff:10.0.0.1"
      })
  void anAddressOutsideTheDocumentationRangesFails(String address) {
    assertThat(PublicDocs.problems("em " + address + " "))
        .contains("line 1: IP address outside the documentation ranges");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "192.0.2.1",
        "198.51.100.7:443",
        "203.0.113.255",
        "2001:db8::1",
        "2001:DB8:1:2:3:4:5:6",
        "2026-12-11T13:15:30Z",
        "OpenAPI 3.1.1",
        "a versão 1.2.3.4.5",
        "Aviso ao integrador: 2026-12-24"
      })
  void aDocumentationAddressATimeAndAVersionPass(String text) {
    assertThat(PublicDocs.problems("em " + text + " ")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"—", "–"})
  void aDashFails(String dash) {
    assertThat(PublicDocs.problems("campo " + dash + " novo")).containsExactly("line 1: dash");
  }
}
