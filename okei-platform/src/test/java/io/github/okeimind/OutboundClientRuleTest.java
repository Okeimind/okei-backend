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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Nenhum código de produção abre uma saída HTTP por conta própria: só o pacote {@code
 * shared.outbound} cria cliente, conexão ou soquete, e o resto usa o {@code OutboundHttp}. A regra
 * olha a classe que cria e também a que chega a ela por outras classes, para um ajudante no meio do
 * caminho não esconder o segundo cliente.
 *
 * <p>Limites: reflexão e bean obtido por interface de biblioteca não aparecem para o ArchUnit; e a
 * regra olha o {@code okei-platform}, sem as bibliotecas de terceiros.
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
          "javax.net.SocketFactory");

  private static final Set<String> URL_CALLS = Set.of("openConnection", "openStream", "getContent");

  /** Tipos do SDK que são clientes: usar um recebido é livre, criar um não. */
  private static final List<String> SDK_CLIENTS =
      List.of(
          "software.amazon.awssdk.core.SdkClient",
          "software.amazon.awssdk.http.SdkHttpClient",
          "software.amazon.awssdk.http.async.SdkAsyncHttpClient");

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
    return Stream.concat(types, calls).findFirst();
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
    return (method.equals("builder") || method.startsWith("create"))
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
                  "SdkClient")) {
            assertThat(message).contains("<" + base + "webhooks.OtherClients$" + bait + "> uses ");
          }
          assertThat(message)
              .doesNotContain("SingleClient")
              .doesNotContain("SingleClientUser")
              .doesNotContain("ListedClient");
        });
  }
}
