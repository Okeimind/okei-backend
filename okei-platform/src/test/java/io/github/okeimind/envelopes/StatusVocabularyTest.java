package io.github.okeimind.envelopes;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.okeimind.envelopes.state.DocumentStatus;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.envelopes.state.SignerStatus;
import io.github.okeimind.envelopes.state.SigningLinkStatus;
import io.github.okeimind.files.FileStatus;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Vocabulário único dos estados, no banco e na API, sem mapa. Cada enumeração tem a lista de
 * valores escrita aqui; o valor serializado em JSON é o mesmo da lista e o mesmo do {@code CHECK}
 * de {@code status} da tabela na migração, e nenhum tipo converte um no outro.
 */
class StatusVocabularyTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String MIGRATION = "/db/migration/V10__envelopes.sql";

  /** Valores de cada enumeração, na ordem. Lista fixa: {@code canceled} com um {@code l}. */
  private static final Map<String, List<String>> VOCABULARY =
      Map.of(
          "envelope",
          List.of("in_progress", "concluding", "completed", "refused", "expired", "canceled"),
          "document",
          List.of("pending", "sealing", "completed", "no_final"),
          "signer",
          List.of("pending", "viewed", "signed", "refused", "canceled"),
          "signing_link",
          List.of("active", "blocked", "replaced", "read_only", "inactive"),
          "file",
          List.of("awaiting_upload", "valid", "rejected"));

  static Stream<Arguments> enumerations() {
    return Stream.of(
        Arguments.of("envelope", EnvelopeStatus.class),
        Arguments.of("document", DocumentStatus.class),
        Arguments.of("signer", SignerStatus.class),
        Arguments.of("signing_link", SigningLinkStatus.class),
        Arguments.of("file", FileStatus.class));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumerations")
  void jsonValueIsTheFixedVocabulary(String table, Class<? extends Enum<?>> type) throws Exception {
    List<String> serialized = new ArrayList<>();
    List<String> stored = new ArrayList<>();
    for (Enum<?> status : type.getEnumConstants()) {
      String json = JSON.writeValueAsString(status);
      serialized.add(JSON.readValue(json, String.class));
      stored.add((String) type.getMethod("value").invoke(status));
      assertThat(JSON.readValue(json, type)).isEqualTo(status);
    }
    assertThat(serialized).containsExactlyElementsOf(VOCABULARY.get(table));
    assertThat(stored).containsExactlyElementsOf(VOCABULARY.get(table));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumerations")
  void databaseCheckHasTheFixedVocabulary(String table, Class<? extends Enum<?>> type)
      throws IOException {
    Matcher check =
        Pattern.compile(
                "CONSTRAINT " + table + "_status_check\\s+CHECK \\(status IN \\(([^)]*)\\)\\)")
            .matcher(migration());
    assertThat(check.find()).as(table).isTrue();
    List<String> values = new ArrayList<>();
    Matcher literal = Pattern.compile("'([a-z_]+)'").matcher(check.group(1));
    while (literal.find()) {
      values.add(literal.group(1));
    }
    assertThat(values).containsExactlyElementsOf(VOCABULARY.get(table));
    assertThat(check.find()).as("um CHECK de status por tabela").isFalse();
  }

  /**
   * Sem mapa: cada enumeração guarda um único texto, o mesmo no banco e no JSON, e os módulos não
   * têm tipo que converta estado.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("enumerations")
  void theValueIsTheOnlyRepresentation(String table, Class<? extends Enum<?>> type)
      throws NoSuchMethodException {
    List<Field> fields =
        Stream.of(type.getDeclaredFields())
            .filter(field -> !field.isEnumConstant() && !field.isSynthetic())
            .filter(field -> !Modifier.isStatic(field.getModifiers()))
            .toList();
    assertThat(fields)
        .singleElement()
        .satisfies(field -> {
          assertThat(field.getName()).isEqualTo("value");
          assertThat(field.getType()).isEqualTo(String.class);
        });
    Method value = type.getMethod("value");
    assertThat(value.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonValue.class))
        .isTrue();
  }

  @Test
  void noModuleHasAStatusMappingType() {
    List<String> mappers =
        new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("io.github.okeimind.envelopes", "io.github.okeimind.files")
                .stream()
                .map(JavaClass::getSimpleName)
                .filter(name -> name.matches(".*(Mapper|Mapping|Converter|Translator).*"))
                .toList();
    assertThat(mappers).isEmpty();
  }

  private static String migration() throws IOException {
    try (InputStream in = StatusVocabularyTest.class.getResourceAsStream(MIGRATION)) {
      assertThat(in).as(MIGRATION).isNotNull();
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
