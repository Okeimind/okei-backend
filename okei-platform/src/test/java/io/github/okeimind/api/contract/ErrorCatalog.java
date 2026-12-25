package io.github.okeimind.api.contract;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.okeimind.api.error.ErrorResponses;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorCodes;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/**
 * Catálogo de códigos de erro: o que o contrato declara em {@code x-error-codes} do esquema {@code
 * Error} e o que o código de produção declara (constantes do {@link ErrorCodes}, o {@code CODE} de
 * toda {@link DomainException} e a tabela de códigos por status do montador).
 */
final class ErrorCatalog {

  /** Campo do esquema {@code Error} com o catálogo. */
  static final String KEY = "x-error-codes";

  private static final String CATALOG = "/components/schemas/Error/" + KEY;

  private ErrorCatalog() {}

  /**
   * Uma entrada do catálogo: status, código e o motivo de reserva, vazio quando o código existe.
   */
  record Entry(int status, String code, String reserved) {}

  static List<Entry> entries(OpenApiContract contract) {
    return entries(contract.root());
  }

  static List<Entry> entries(JsonNode contract) {
    List<Entry> entries = new ArrayList<>();
    for (JsonNode entry : contract.at(CATALOG)) {
      entries.add(
          new Entry(
              entry.path("status").asInt(0),
              entry.path("code").asString(""),
              entry.path("reserved").asString("")));
    }
    return entries;
  }

  /** Códigos que o código de produção declara. */
  static Set<String> declaredCodes() {
    return declaredCodes(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS, "io.github.okeimind");
  }

  /** Códigos declarados, lidos dos pacotes dados com a opção de importação dada. */
  static Set<String> declaredCodes(ImportOption option, String... packages) {
    Set<String> codes = new TreeSet<>(constants(ErrorCodes.class));
    codes.addAll(ErrorResponses.CODES_BY_STATUS.values());
    for (JavaClass type :
        new ClassFileImporter().withImportOption(option).importPackages(packages)) {
      if (type.isAssignableTo(DomainException.class)
          && !type.isEquivalentTo(DomainException.class)) {
        codes.addAll(codeOf(type.reflect()));
      }
    }
    return codes;
  }

  /**
   * Problemas do catálogo nos dois sentidos: código do código fora do catálogo; código do catálogo
   * sem código nem reserva; código reservado que já existe; status da tabela do montador diferente
   * do catálogo.
   */
  static List<String> problems(OpenApiContract contract, Set<String> declared) {
    List<Entry> entries = entries(contract);
    Set<String> catalogued = new TreeSet<>();
    entries.forEach(entry -> catalogued.add(entry.code()));
    List<String> problems = new ArrayList<>();
    for (String code : declared) {
      if (!catalogued.contains(code)) {
        problems.add("code without a catalog entry: " + code);
      }
    }
    for (Entry entry : entries) {
      if (entry.reserved().isEmpty() && !declared.contains(entry.code())) {
        problems.add("catalog entry without code nor reservation: " + entry.code());
      }
      if (!entry.reserved().isEmpty() && declared.contains(entry.code())) {
        problems.add("reserved catalog entry that the code declares: " + entry.code());
      }
    }
    for (Map.Entry<Integer, String> derived : ErrorResponses.CODES_BY_STATUS.entrySet()) {
      if (!entries.contains(new Entry(derived.getKey(), derived.getValue(), ""))) {
        problems.add(
            "status "
                + derived.getKey()
                + " with code "
                + derived.getValue()
                + " not in the catalog");
      }
    }
    return problems;
  }

  /** O catálogo tem o código com o status. */
  static boolean has(OpenApiContract contract, int status, String code) {
    return entries(contract).stream()
        .anyMatch(entry -> entry.status() == status && entry.code().equals(code));
  }

  private static Set<String> constants(Class<?> type) {
    Set<String> values = new TreeSet<>();
    for (Field field : type.getDeclaredFields()) {
      int modifiers = field.getModifiers();
      if (Modifier.isPublic(modifiers)
          && Modifier.isStatic(modifiers)
          && Modifier.isFinal(modifiers)
          && field.getType() == String.class) {
        values.add(read(field));
      }
    }
    return values;
  }

  private static Set<String> codeOf(Class<?> type) {
    try {
      Field field = type.getDeclaredField("CODE");
      return Set.of(read(field));
    } catch (NoSuchFieldException missing) {
      return Set.of();
    }
  }

  private static String read(Field field) {
    try {
      field.setAccessible(true);
      return (String) field.get(null);
    } catch (IllegalAccessException error) {
      throw new IllegalStateException("cannot read " + field, error);
    }
  }
}
