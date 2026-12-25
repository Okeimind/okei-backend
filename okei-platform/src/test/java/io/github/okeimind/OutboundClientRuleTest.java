package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Nenhum código de produção abre uma saída HTTP por conta própria: só o pacote {@code
 * shared.outbound} cria cliente, conexão ou soquete, e o resto usa o {@code OutboundHttp}. A regra
 * olha a classe que cria e também a que chega a ela por outras classes, para um ajudante no meio do
 * caminho não esconder o segundo cliente.
 *
 * <p>Limites: reflexão e bean obtido por interface de biblioteca não aparecem para o ArchUnit; a
 * regra olha o {@code okei-platform}, sem o que as bibliotecas de terceiros abrem por dentro; e só
 * vê os tipos das listas daqui. O guia {@code docs/dev/outbound-http.md} diz o que fica de fora.
 */
class OutboundClientRuleTest {

  static final String RULE_NAME = "HTTP clients and sockets only in shared.outbound";

  /** Classes de produção fora do pacote que criam cliente. Lista fixa, cada uma com o motivo. */
  private static final Map<String, String> EXCEPTIONS =
      Map.of(
          "io.github.okeimind.files.adapters.s3.S3StorageAdapter",
          "SDK do storage, com endpoint de configuração e nunca de integrador",
          "io.github.okeimind.shared.adapters.worm.S3WormClients",
          "SDK da WORM, com endpoint de configuração e nunca de integrador");

  private static final List<String> FORBIDDEN_PACKAGES =
      List.of(
          "org.apache.hc.client5.http.impl",
          "org.apache.hc.client5.http.fluent",
          "org.apache.hc.core5.http.impl",
          "org.apache.http",
          "java.net.http",
          "okhttp3",
          "org.springframework.web.client",
          "org.springframework.web.reactive.function.client",
          "org.springframework.web.service",
          "org.springframework.http.client",
          "eu.europa.esig.dss.service.http");

  private static final List<String> FORBIDDEN_TYPES =
      List.of(
          "java.net.URLConnection",
          "java.net.Socket",
          "java.nio.channels.SocketChannel",
          "java.nio.channels.AsynchronousSocketChannel",
          "javax.net.SocketFactory",
          "eu.europa.esig.dss.spi.client.http.NativeHTTPDataLoader",
          "org.springframework.core.io.UrlResource");

  private static final String VERIFIER =
      "eu.europa.esig.dss.spi.validation.CommonCertificateVerifier";

  /**
   * Construtores do DSS que criam um carregador de rede por conta própria, pelos parâmetros. Os que
   * recebem o carregador são livres.
   */
  private static final Map<String, Set<List<String>>> OWN_LOADER_CONSTRUCTORS =
      Map.of(
          VERIFIER,
          Set.of(List.of()),
          "eu.europa.esig.dss.spi.x509.aia.DefaultAIASource",
          Set.of(List.of()),
          "eu.europa.esig.dss.service.ocsp.OnlineOCSPSource",
          Set.of(List.of()),
          "eu.europa.esig.dss.service.crl.OnlineCRLSource",
          Set.of(List.of()),
          "eu.europa.esig.dss.service.tsp.OnlineTSPSource",
          Set.of(List.of(), List.of("java.lang.String")));

  private static final Set<String> URL_CALLS = Set.of("openConnection", "openStream", "getContent");

  /** Tipos do SDK que são clientes: usar um recebido é livre, criar um não. */
  private static final List<String> SDK_CLIENTS =
      List.of(
          "software.amazon.awssdk.core.SdkClient",
          "software.amazon.awssdk.http.SdkHttpClient",
          "software.amazon.awssdk.http.async.SdkAsyncHttpClient");

  private static final Set<String> SDK_FACTORIES = Set.of("builder", "crtBuilder", "crtCreate");

  static ArchRule onlyTheOutboundPackageOpensConnections(String root, Set<String> exceptions) {
    return classes()
        .should(
            new ArchCondition<JavaClass>(RULE_NAME) {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (isAllowed(root, exceptions, origin)) {
                  return;
                }
                directUse(origin)
                    .ifPresentOrElse(
                        use ->
                            events.add(
                                SimpleConditionEvent.violated(
                                    origin, "Class <" + origin.getName() + "> uses " + use)),
                        () ->
                            reached(root, exceptions, origin)
                                .ifPresent(target ->
                                    events.add(
                                        SimpleConditionEvent.violated(
                                            origin,
                                            "Class <"
                                                + origin.getName()
                                                + "> reaches "
                                                + target))));
              }
            });
  }

  private static boolean isAllowed(String root, Set<String> exceptions, JavaClass type) {
    return isUnder(root + ".shared.outbound", type.getPackageName())
        || exceptions.stream()
            .anyMatch(name -> type.getName().equals(name) || type.getName().startsWith(name + "$"));
  }

  private static Optional<String> directUse(JavaClass origin) {
    Stream<String> types =
        origin.getDirectDependenciesFromSelf().stream()
            .map(dependency -> dependency.getTargetClass().getBaseComponentType())
            .filter(OutboundClientRuleTest::isForbidden)
            .map(JavaClass::getName);
    Stream<String> calls =
        Stream.<JavaCodeUnitAccess<?>>concat(
                origin.getMethodCallsFromSelf().stream(),
                origin.getMethodReferencesFromSelf().stream())
            .filter(OutboundClientRuleTest::isForbiddenCall)
            .map(call -> call.getTarget().getFullName());
    Stream<String> constructors =
        Stream.<JavaCodeUnitAccess<?>>concat(
                origin.getConstructorCallsFromSelf().stream(),
                origin.getConstructorReferencesFromSelf().stream())
            .filter(OutboundClientRuleTest::createsItsOwnLoader)
            .map(call -> call.getTarget().getFullName());
    Stream<String> verifiers =
        opensAVerifierWithTheDefaultSources(origin)
            ? Stream.of(VERIFIER + " without the literal true")
            : Stream.empty();
    return Stream.of(types, calls, constructors, verifiers)
        .flatMap(Function.identity())
        .findFirst();
  }

  private static boolean createsItsOwnLoader(JavaCodeUnitAccess<?> call) {
    return OWN_LOADER_CONSTRUCTORS
        .getOrDefault(call.getTargetOwner().getName(), Set.of())
        .contains(
            call.getTarget().getRawParameterTypes().stream().map(JavaClass::getName).toList());
  }

  /**
   * O {@code CommonCertificateVerifier(boolean)} só deixa de criar a fonte de AIA de rede com
   * {@code true}. O ArchUnit não vê o argumento; o bytecode da classe diz se ele é o literal.
   */
  private static boolean opensAVerifierWithTheDefaultSources(JavaClass origin) {
    if (origin.getConstructorReferencesFromSelf().stream()
        .anyMatch(OutboundClientRuleTest::isVerifierWithFlag)) {
      return true;
    }
    return origin.getConstructorCallsFromSelf().stream()
            .anyMatch(OutboundClientRuleTest::isVerifierWithFlag)
        && !everyVerifierFlagIsTheLiteralTrue(origin);
  }

  private static boolean isVerifierWithFlag(JavaCodeUnitAccess<?> call) {
    return call.getTargetOwner().getName().equals(VERIFIER)
        && call.getTarget().getRawParameterTypes().size() == 1;
  }

  private static boolean everyVerifierFlagIsTheLiteralTrue(JavaClass origin) {
    byte[] bytecode;
    try (InputStream in = origin.getSource().orElseThrow().getUri().toURL().openStream()) {
      bytecode = in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    for (MethodModel method : ClassFile.of().parse(bytecode).methods()) {
      CodeElement previous = null;
      for (CodeElement element : method.code().map(CodeModel::elementList).orElse(List.of())) {
        if (element instanceof LineNumber) {
          continue;
        }
        // Um desvio que chega aqui põe um rótulo entre os dois, e o valor deixa de ser certo.
        if (element instanceof InvokeInstruction call
            && call.owner().asInternalName().equals(VERIFIER.replace('.', '/'))
            && call.name().equalsString("<init>")
            && call.type().equalsString("(Z)V")
            && !(previous instanceof ConstantInstruction constant
                && Integer.valueOf(1).equals(constant.constantValue()))) {
          return false;
        }
        previous = element;
      }
    }
    return true;
  }

  private static boolean isForbidden(JavaClass type) {
    return FORBIDDEN_PACKAGES.stream().anyMatch(name -> isUnder(name, type.getPackageName()))
        || FORBIDDEN_TYPES.stream().anyMatch(type::isAssignableTo);
  }

  private static boolean isForbiddenCall(JavaCodeUnitAccess<?> call) {
    JavaClass owner = call.getTargetOwner();
    String method = call.getTarget().getName();
    if (owner.getName().equals("java.net.URL")) {
      return URL_CALLS.contains(method);
    }
    return (SDK_FACTORIES.contains(method) || method.startsWith("create"))
        && SDK_CLIENTS.stream().anyMatch(owner::isAssignableTo);
  }

  /** A primeira classe do projeto, alcançada por dependências, que abre uma saída. */
  private static Optional<String> reached(String root, Set<String> exceptions, JavaClass origin) {
    Set<JavaClass> seen = new HashSet<>(Set.of(origin));
    Deque<JavaClass> pending = new ArrayDeque<>(seen);
    while (!pending.isEmpty()) {
      for (Dependency dependency : pending.remove().getDirectDependenciesFromSelf()) {
        JavaClass target = dependency.getTargetClass().getBaseComponentType();
        if (!isUnder(root, target.getPackageName())
            || isAllowed(root, exceptions, target)
            || !seen.add(target)) {
          continue;
        }
        if (directUse(target).isPresent()) {
          return Optional.of(target.getName());
        }
        pending.add(target);
      }
    }
    return Optional.empty();
  }

  private static boolean isUnder(String root, String packageName) {
    return packageName.equals(root) || packageName.startsWith(root + ".");
  }

  private static JavaClasses production() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        // O okei-devtools entra só em escopo test e não é código de produção.
        .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
        .withImportOption(new SealSignerArtifact())
        .importPackages("io.github.okeimind");
  }

  @Test
  void productionCodeFollowsTheRule() {
    JavaClasses production = production();
    assertThat(production.contain("io.github.okeimind.shared.outbound.OutboundHttp")).isTrue();
    assertThat(production.contain("io.github.okeimind.shared.adapters.tsa.TsaHttpClient")).isTrue();
    onlyTheOutboundPackageOpensConnections("io.github.okeimind", EXCEPTIONS.keySet())
        .check(production);
  }

  /** Exceção que deixou de criar cliente sai da lista, e cada uma é vista pela regra sem ela. */
  @Test
  void everyListedExceptionStillCreatesAClient() {
    JavaClasses production = production();
    for (String name : EXCEPTIONS.keySet()) {
      assertThat(directUse(production.get(name))).as(name).isPresent();
    }
    assertThat(directUse(production.get("io.github.okeimind.shared.outbound.OutboundHttp")))
        .as("a regra enxerga o cliente único")
        .isPresent();
  }

  @Test
  void baitsOutsideThePackageAreRejected() {
    JavaClasses baits = new ClassFileImporter().importPackages("archfixtures.outbound");
    String base = "archfixtures.outbound.";
    assertThatThrownBy(() ->
            onlyTheOutboundPackageOpensConnections(
                    "archfixtures.outbound", Set.of(base + "storage.ListedClient"))
                .check(baits))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains(RULE_NAME)
              .contains("<" + base + "webhooks.ClientCreator> uses org.apache.hc.client5.http.impl")
              .contains(
                  "<" + base + "webhooks.TwoHopCaller> reaches " + base + "webhooks.ClientCreator");
          for (String bait :
              List.of(
                  "AsyncClient",
                  "JdkClient",
                  "Connection",
                  "UrlOpen",
                  "UrlStream",
                  "SpringRestClient",
                  "SpringRestTemplate",
                  "PlainSocket",
                  "Channel",
                  "TlsSocket",
                  "DssLoader",
                  "SdkClient",
                  "SdkCrtBuilder",
                  "SdkCrtClient",
                  "SpringUrlResource",
                  "DssNativeLoader",
                  "DssAia",
                  "DssAiaReference",
                  "DssOcsp",
                  "DssCrl",
                  "DssTsp",
                  "DssTspWithoutUrl",
                  "DssVerifier",
                  "DssVerifierSubclass",
                  "DssVerifierFalse",
                  "DssVerifierUnknownFlag",
                  "DssVerifierSometimesTrue",
                  "DssVerifierReference")) {
            assertThat(message).contains("<" + base + "webhooks.OtherClients$" + bait + "> uses ");
          }
          assertThat(message)
              .contains("<" + base + "storage.ListedClientCopy> uses ")
              .doesNotContain("SingleClient")
              .doesNotContain("SingleClientUser")
              .doesNotContain("OfflineDss")
              .doesNotContain("ListedClient>")
              .doesNotContain("ListedClient$");
        });
  }
}
