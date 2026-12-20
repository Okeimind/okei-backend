package io.github.okeimind.privacy.crypto;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.security.Key;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Fronteira do pacote {@code privacy.crypto}: chega às chaves só pela interface pública do {@code
 * KeyService}, nunca pelo repositório do keystore, pela {@code KmsPort} ou por JDBC; não compara
 * bytes nem texto fora do {@link MessageDigest#isEqual}; e nenhum método público devolve ou recebe
 * chave, subchave ou {@code byte[]} de chave. Cada regra tem isca em {@code archfixtures}.
 */
class CryptoBoundaryTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.cryptoboundary";

  /**
   * Métodos públicos em que {@code byte[]} é texto cifrado ou imagem, como {@code Classe.método}.
   * Lista fixa: qualquer outro {@code byte[]} numa assinatura pública reprova.
   */
  private static final Set<String> CIPHERTEXT_OR_IMAGE =
      Set.of(
          "FieldCrypto.encrypt",
          "FieldCrypto.decrypt",
          "ImageCrypto.encrypt",
          "ImageCrypto.decrypt");

  /** Comparações que param no primeiro byte ou caractere diferente. */
  private static final Set<String> VARIABLE_TIME_COMPARISONS =
      Set.of(
          Arrays.class.getName() + ".equals",
          Arrays.class.getName() + ".mismatch",
          Arrays.class.getName() + ".compare",
          String.class.getName() + ".equals",
          String.class.getName() + ".contentEquals",
          String.class.getName() + ".equalsIgnoreCase",
          String.class.getName() + ".compareTo",
          Objects.class.getName() + ".equals");

  private static JavaClasses production;
  private static JavaClasses fixtures;

  @BeforeAll
  static void importClasses() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT + ".privacy");
    fixtures = new ClassFileImporter().importPackages(FIXTURES);
  }

  // Regras

  static ArchRule cryptoReachesKeysOnlyThroughTheKeyService(String root) {
    return noClasses()
        .that()
        .resideInAPackage(root + ".privacy.crypto..")
        .should()
        .dependOnClassesThat(keyMaterialOutsideTheKeyService(root));
  }

  private static DescribedPredicate<JavaClass> keyMaterialOutsideTheKeyService(String root) {
    return resideInAnyPackage(
            root + ".privacy.internal..",
            root + ".privacy.adapters..",
            "..keystore..",
            "java.sql..",
            "javax.sql..",
            "org.springframework.jdbc..")
        .or(
            describe(
                "are the KmsPort or have Keystore in the name",
                (JavaClass type) ->
                    type.getName().equals(root + ".privacy.KmsPort")
                        || type.getSimpleName().contains("Keystore")));
  }

  static ArchRule cryptoComparesOnlyInConstantTime(String root) {
    return noClasses()
        .that()
        .resideInAPackage(root + ".privacy.crypto..")
        .should()
        .callMethodWhere(
            describe(
                "compares bytes or text in variable time",
                (JavaCodeUnitAccess<?> access) -> isVariableTimeComparison(access)));
  }

  private static boolean isVariableTimeComparison(JavaCodeUnitAccess<?> access) {
    String name = access.getTargetOwner().getName() + "." + access.getName();
    return VARIABLE_TIME_COMPARISONS.contains(name);
  }

  /** Assinaturas públicas que devolvem ou recebem chave, subchave ou {@code byte[]} de chave. */
  static List<String> keyMaterialInPublicSignatures(JavaClasses classes, String root) {
    List<String> violations = new ArrayList<>();
    for (JavaClass type : classes) {
      if (!type.getPackageName().startsWith(root + ".privacy.crypto")
          || !type.getModifiers().contains(JavaModifier.PUBLIC)) {
        continue;
      }
      for (JavaCodeUnit unit : type.getCodeUnits()) {
        if (!unit.getModifiers().contains(JavaModifier.PUBLIC)) {
          continue;
        }
        String where = type.getSimpleName() + "." + unit.getName();
        List<JavaClass> types = new ArrayList<>(unit.getRawParameterTypes());
        types.add(unit.getRawReturnType());
        for (JavaClass used : types) {
          if (isKeyMaterial(used, root)
              || (isByteArray(used) && !CIPHERTEXT_OR_IMAGE.contains(where))) {
            violations.add(unit.getFullName() + " uses " + used.getName());
          }
        }
      }
    }
    return violations;
  }

  private static boolean isKeyMaterial(JavaClass type, String root) {
    return type.isAssignableTo(Key.class)
        || type.getName().equals(root + ".privacy.SignerSubkeys")
        || type.getName().equals(root + ".privacy.GeneratedDataKey")
        || type.getName().equals(root + ".privacy.KmsPort");
  }

  private static boolean isByteArray(JavaClass type) {
    return type.isArray() && type.getComponentType().getName().equals("byte");
  }

  // Código de produção

  @Test
  void productionCryptoReachesKeysOnlyThroughTheKeyService() {
    cryptoReachesKeysOnlyThroughTheKeyService(ROOT).check(production);
  }

  @Test
  void productionCryptoComparesOnlyInConstantTime() {
    cryptoComparesOnlyInConstantTime(ROOT).check(production);
  }

  @Test
  void productionTrailHmacComparesWithMessageDigestIsEqual() {
    JavaClass trailHmac = production.get(TrailHmac.class);
    List<String> references = new ArrayList<>();
    trailHmac
        .getMethodReferencesFromSelf()
        .forEach(r -> references.add(r.getTarget().getFullName()));
    trailHmac.getMethodCallsFromSelf().forEach(c -> references.add(c.getTarget().getFullName()));

    assertThat(references).contains("java.security.MessageDigest.isEqual([B, [B)");
  }

  @Test
  void noPublicMethodOfProductionCryptoTakesOrReturnsKeyMaterial() {
    assertThat(production.containPackage(ROOT + ".privacy.crypto")).isTrue();
    assertThat(keyMaterialInPublicSignatures(production, ROOT)).isEmpty();
  }

  @Test
  void theScanSeesThePublicByteArraysOfTheCiphertextAndTheImage() {
    List<String> byteArrays = new ArrayList<>();
    for (JavaClass type : production) {
      if (!type.getPackageName().equals(ROOT + ".privacy.crypto")
          || !type.getModifiers().contains(JavaModifier.PUBLIC)) {
        continue;
      }
      for (JavaCodeUnit unit : type.getCodeUnits()) {
        boolean usesBytes =
            unit.getRawParameterTypes().stream().anyMatch(CryptoBoundaryTest::isByteArray)
                || isByteArray(unit.getRawReturnType());
        if (unit.getModifiers().contains(JavaModifier.PUBLIC) && usesBytes) {
          byteArrays.add(type.getSimpleName() + "." + unit.getName());
        }
      }
    }

    assertThat(byteArrays).containsExactlyInAnyOrderElementsOf(CIPHERTEXT_OR_IMAGE);
  }

  // Iscas

  @Test
  void cryptoReachingTheKeystoreRepositoryOrTheKmsIsRejected() {
    assertThatThrownBy(() -> cryptoReachesKeysOnlyThroughTheKeyService(FIXTURES).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error ->
            assertThat(error.getMessage())
                .contains(FIXTURES + ".privacy.crypto.RepositoryBackedCrypto")
                .contains(FIXTURES + ".privacy.crypto.KmsBackedCrypto")
                .doesNotContain(FIXTURES + ".privacy.crypto.FieldCrypto."));
  }

  @Test
  void comparingInVariableTimeIsRejected() {
    assertThatThrownBy(() -> cryptoComparesOnlyInConstantTime(FIXTURES).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error ->
            assertThat(error.getMessage())
                .contains(FIXTURES + ".privacy.crypto.ArraysComparingHmac")
                .contains(FIXTURES + ".privacy.crypto.StringComparingHmac")
                .doesNotContain(FIXTURES + ".privacy.crypto.FieldCrypto."));
  }

  @Test
  void publicMethodsWithKeyMaterialAreRejected() {
    List<String> violations = keyMaterialInPublicSignatures(fixtures, FIXTURES);

    assertThat(violations)
        .anyMatch(v -> v.contains("KeyLeakingCrypto.<init>(javax.crypto.SecretKey)"))
        .anyMatch(v -> v.contains("KeyLeakingCrypto.subkey(java.lang.String)"))
        .anyMatch(v -> v.contains("KeyLeakingCrypto.sealWith([B, java.lang.String)"))
        .anyMatch(v -> v.contains("KeyLeakingCrypto.subkeys(java.lang.String)"))
        .anyMatch(v -> v.contains("KeyLeakingCrypto.secret()"))
        .noneMatch(v -> v.contains("packagePrivateIsNotPublic"))
        .anyMatch(v -> v.contains("KmsBackedCrypto.<init>"))
        .noneMatch(v -> v.contains(".FieldCrypto."));
  }
}
