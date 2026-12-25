package io.github.okeimind;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.conditions.ArchConditions.be;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaEnumConstant;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.github.okeimind.tenancy.TenantScoped;
import java.net.DatagramSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SocketChannel;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.InstantSource;
import java.time.chrono.Chronology;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.Deque;
import java.util.GregorianCalendar;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalApplicationListener;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.servlet.function.HandlerFunction;
import org.springframework.web.servlet.function.RouterFunction;

/**
 * Regras de fronteira entre os módulos do okei-platform.
 *
 * <p>Cada regra recebe a raiz dos pacotes. Sobre o código de produção a raiz é {@code
 * io.github.okeimind}; sobre as classes-isca é um subpacote de {@code archfixtures}, que imita a
 * mesma estrutura de módulos. Enquanto um módulo estiver vazio, a regra passa no código de produção
 * sem nada a verificar, e a isca é o que mostra que ela pega a violação.
 */
class ArchitectureTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures";

  static final List<String> MODULES =
      List.of(
          "shared",
          "tenancy",
          "iam",
          "idempotency",
          "files",
          "envelopes",
          "signing",
          "notifications",
          "privacy",
          "audit",
          "sealing",
          "webhooks",
          "validator",
          "usage",
          "api",
          "ops");

  /** Tipos do Spring que atendem uma requisição sem ser método de controller. */
  private static final List<Class<?>> ROUTES_OUTSIDE_CONTROLLERS =
      List.of(
          RouterFunction.class,
          HandlerFunction.class,
          HttpRequestHandler.class,
          org.springframework.web.servlet.mvc.Controller.class);

  /**
   * Tipos de acesso a banco: a classe que usa um tipo atribuível a um deles é um repositório (DAO).
   * O {@code JdbcTemplate} entra pelo {@code JdbcOperations}, e o {@code
   * NamedParameterJdbcTemplate} pelo {@code NamedParameterJdbcOperations}. O {@code DataSource}
   * fica fora de propósito: a classe do {@code tenancy} que abre o contexto de tenant o usa sem ser
   * repositório.
   */
  private static final Set<String> DATA_ACCESS_TYPES =
      Set.of(
          "org.springframework.jdbc.core.JdbcOperations",
          "org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations",
          "org.springframework.jdbc.core.simple.JdbcClient",
          "jakarta.persistence.EntityManager");

  private static final Set<String> ENTITY_ANNOTATIONS =
      Set.of(
          "jakarta.persistence.Entity", "org.springframework.data.relational.core.mapping.Table");

  /**
   * Propagações com que o método roda, ou pode rodar, sem transação mesmo anotado com
   * {@code @Transactional}. {@code SUPPORTS} roda sem transação quando não há uma em curso.
   */
  private static final Set<String> NO_TRANSACTION =
      Set.of(
          Propagation.NEVER.name(), Propagation.NOT_SUPPORTED.name(), Propagation.SUPPORTS.name());

  private static final Set<String> URL_OPENING_METHODS = Set.of("openStream", "openConnection");

  /**
   * Parâmetros dos construtores de {@link GregorianCalendar} que partem da hora atual: sem nenhum
   * deles, ou só com zona e idioma. Os construtores com ano, mês e dia recebem a data.
   */
  private static final Set<String> CALENDAR_WITHOUT_DATE =
      Set.of(TimeZone.class.getName(), Locale.class.getName());

  /** Métodos de {@link Clock} que criam um relógio ligado ao relógio do sistema. */
  private static final Set<String> SYSTEM_CLOCK_FACTORIES =
      Set.of(
          "systemUTC", "systemDefaultZone", "system", "tickMillis", "tickSeconds", "tickMinutes");

  /**
   * Bibliotecas que o validator pode usar, além dos próprios pacotes e de {@code shared}: o JDK, as
   * anotações JSpecify, o DSS para a validação offline, o Spring web e o Thymeleaf para as páginas,
   * e o Spring JDBC para ler a projeção mascarada, que é tabela do próprio validator. Os pacotes de
   * rede, de cliente HTTP e as fontes online do DSS ficam de fora pela lista de proibidos.
   */
  private static final List<String> VALIDATOR_ALLOWED_LIBRARIES =
      List.of(
          "java..",
          "javax..",
          "org.jspecify..",
          "eu.europa.esig.dss..",
          "org.springframework.web..",
          "org.springframework.http..",
          "org.springframework.ui..",
          "org.springframework.stereotype..",
          "org.springframework.validation..",
          "org.springframework.context.annotation..",
          "org.springframework.beans.factory.annotation..",
          "org.thymeleaf..",
          "org.springframework.jdbc..",
          "org.springframework.dao..");

  /**
   * Repositórios de tabela sem tenant, dispensados de implementar {@link TenantScoped}. Chave: nome
   * completo da classe. Valor: o motivo da dispensa. Quem acrescenta um repositório sem tenant
   * acrescenta a linha aqui.
   */
  private static final Map<String, String> NON_TENANT_REPOSITORIES =
      Map.ofEntries(
          Map.entry(
              "io.github.okeimind.ops.internal.jobs.SchedulerLocks",
              "trava das tarefas recorrentes na tabela shedlock, que não tem dado de tenant"),
          Map.entry(
              "io.github.okeimind.ops.internal.jobs.SchedulerLocks$LimitedLocks",
              "corte do prazo da trava na mesma tabela shedlock, sem dado de tenant"),
          Map.entry(
              "io.github.okeimind.shared.ControlRuns",
              "tabela sem tenant: última conclusão dos controles periódicos em control_run, só o"
                  + " controle, o ambiente, o instante do banco e a contagem"),
          Map.entry(
              "io.github.okeimind.files.internal.StorageLocationRepository",
              "tabela sem tenant: rotas de storage em storage_location"),
          Map.entry(
              "io.github.okeimind.api.internal.ratelimit.BucketStateRepository",
              "tabela sem tenant: estado dos baldes do limite em rate_limit_bucket, só o resumo HMAC,"
                  + " o estado serializado e o vencimento"),
          Map.entry(
              "io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository",
              "keystore separado, sem RLS: kek e signer_key guardam só o key_ref opaco e a conta"),
          Map.entry(
              "io.github.okeimind.privacy.internal.keys.SignerKeyRepository",
              "porta do repositório do keystore separado, sem tenant"),
          Map.entry(
              "io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository",
              "signer_key_tombstone no banco principal, sem tenant e sem RLS: só key_ref opaco,"
                  + " instante e motivo da destruição de chave"),
          Map.entry(
              "io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository",
              "porta do repositório de signer_key_tombstone, sem tenant"),
          Map.entry(
              "io.github.okeimind.privacy.internal.keys.SignerKeyRewriteRepository",
              "signer_key_rewrite no keystore separado, sem tenant e sem RLS: estado da reescrita"
                  + " por resto de partição, sem chave nem key_ref; na mesma transação, o pedido do"
                  + " ciclo de WAL na linha wal_cycle da maintenance_run, também sem tenant, sem chave"
                  + " e sem key_ref"),
          Map.entry(
              "io.github.okeimind.iam.internal.JdbcOperatorRepository",
              "tabela operator, sem tenant e sem RLS: o cadastro dos operadores da plataforma não"
                  + " pertence a organização nenhuma"),
          Map.entry(
              "io.github.okeimind.iam.internal.OperatorRepository",
              "porta do repositório de operator, sem tenant"),
          Map.entry(
              "io.github.okeimind.audit.internal.DestroyedKeyEventCheck",
              "lê só a função de bootstrap list_destroyed_key_events, sem tenant: key_ref opaco e"
                  + " quantidade de eventos signer.key_destroyed de todos os tenants"));

  /**
   * Geradores sem garantia criptográfica. O módulo {@code iam} tira o {@code key_id} e o segredo só
   * do {@code SecureRandom}, que não está aqui: o {@code SecureRandom} estende {@code Random}, mas
   * a regra olha o tipo que a classe referencia.
   */
  private static final Set<String> NON_CRYPTOGRAPHIC_RANDOM =
      Set.of(
          "java.util.Random",
          "java.util.SplittableRandom",
          "java.util.concurrent.ThreadLocalRandom",
          "java.util.random.RandomGenerator",
          "java.util.random.RandomGeneratorFactory");

  /** Classes com {@code main} de linha de comando no código de produção. Lista fixa. */
  static final Set<String> MAIN_CLASSES =
      Set.of("io.github.okeimind.OkeiApplication", "io.github.okeimind.ops.cli.OpsTool");

  /** O comparador único do segredo da chave de API. */
  private static final String SECRET_COMPARATOR = "iam.internal.SecretComparator";

  /** Métodos que comparam arrays de bytes, de {@code Arrays} e de {@code ByteBuffer}. */
  private static final Set<String> BYTE_COMPARISONS =
      Set.of("equals", "compare", "compareUnsigned", "mismatch", "deepEquals", "compareTo");

  /** Métodos que comparam texto. */
  private static final Set<String> TEXT_COMPARISONS =
      Set.of(
          "equals",
          "equalsIgnoreCase",
          "contentEquals",
          "compareTo",
          "compareToIgnoreCase",
          "regionMatches",
          "startsWith",
          "endsWith",
          "contains",
          "indexOf",
          "matches");

  /** Expressão do escopo de API exigida em cada método de controller da {@code /v1}. */
  private static final java.util.regex.Pattern SCOPE_EXPRESSION =
      java.util.regex.Pattern.compile("hasAuthority\\('SCOPE_[a-z]+(:[a-z]+)?'\\)");

  private static final String PRE_AUTHORIZE =
      "org.springframework.security.access.prepost.PreAuthorize";
  private static final String REQUEST_MAPPING =
      "org.springframework.web.bind.annotation.RequestMapping";

  /** Classes de {@code Math.random}: o método usa um {@code Random} comum. */
  private static final Set<String> MATH_CLASSES =
      Set.of(Math.class.getName(), StrictMath.class.getName());

  private static JavaClasses production;

  @BeforeAll
  static void importProductionClasses() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            // O okei-devtools entra só em escopo test e não é código de produção.
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .withImportOption(new SealSignerArtifact())
            .importPackages(ROOT);
  }

  private static JavaClasses fixtures(String rule) {
    return new ClassFileImporter().importPackages(FIXTURES + "." + rule);
  }

  // Regras

  /**
   * Regra 1: um módulo usa outro só pelos tipos da raiz do pacote dele, e nunca pelos repositórios,
   * entidades e adaptadores, onde quer que estejam.
   */
  static ArchRule modulesUseOnlyThePublicInterfaceOfOtherModules(String root) {
    return classes()
        .should(
            new ArchCondition<JavaClass>(
                "use another module only through the public types at the root of its package, "
                    + "never through its repositories, entities or adapters") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                Optional<String> originModule = moduleOf(root, origin.getPackageName());
                for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                  JavaClass target = dependency.getTargetClass().getBaseComponentType();
                  Optional<String> targetModule = moduleOf(root, target.getPackageName());
                  if (targetModule.isEmpty() || targetModule.equals(originModule)) {
                    continue;
                  }
                  String module = targetModule.get();
                  String reason;
                  if (!target.getPackageName().equals(root + "." + module)
                      && !isPublicSubpackage(root, target.getPackageName())) {
                    reason = "outside the root package of module " + module;
                  } else if (isRepository(target)) {
                    reason = "repository of module " + module;
                  } else if (isEntity(target)) {
                    reason = "entity of module " + module;
                  } else if (isAdapter(target)) {
                    reason = "adapter of module " + module;
                  } else {
                    continue;
                  }
                  events.add(
                      SimpleConditionEvent.violated(
                          dependency, dependency.getDescription() + " (" + reason + ")"));
                }
              }
            });
  }

  /**
   * Subpacotes que fazem parte da interface pública do módulo, além da raiz dele. O componente de
   * acesso ao storage por ambiente fica em {@code tenancy.environment} e é chamado pelos módulos
   * que gravam objetos. O HMAC da trilha e a cifra de campo e de imagem ficam em {@code
   * privacy.crypto}, usados como beans montados pela {@code privacy} (regra 16). A paginação fica
   * em {@code api.paging}, usada pelos repositórios de listagem em {@code <módulo>.internal}. A
   * identidade e o cadastro dos operadores ficam em {@code iam.operator}, usados pela ferramenta de
   * operação e pelas ferramentas internas futuras. O cliente HTTP de saída e a leitura da URL ficam
   * em {@code shared.outbound}, usados pelos webhooks. A abertura de PDF com limites fica em {@code
   * shared.pdf}, e a porta que abre o arquivo de terceiro, em {@code shared.pdf.gate}. Só o pacote
   * exato: os pacotes abaixo dele continuam fora da interface.
   */
  static final Set<String> PUBLIC_SUBPACKAGES =
      Set.of(
          "tenancy.environment",
          "privacy.crypto",
          "api.paging",
          "iam.operator",
          "shared.outbound",
          "shared.pdf",
          "shared.pdf.gate");

  private static boolean isPublicSubpackage(String root, String packageName) {
    return PUBLIC_SUBPACKAGES.stream().anyMatch(sub -> packageName.equals(root + "." + sub));
  }

  /** Regra 1, complemento: repositórios e entidades ficam em {@code <módulo>.internal}. */
  static ArchRule repositoriesAndEntitiesStayInternal(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and(
            describe(
                "are repositories or entities",
                (JavaClass type) -> isRepository(type) || isEntity(type)))
        .should(
            be(
                describe(
                    "in the internal package of their module",
                    (JavaClass type) -> isInInternalOfItsModule(root, type))));
  }

  /** Regra 2: controllers só em {@code api} e no submódulo {@code web} de signing e validator. */
  static ArchRule controllersOnlyInApiAndWebPackages(String root) {
    return classes()
        .that()
        .areAnnotatedWith(Controller.class)
        .or()
        .areMetaAnnotatedWith(Controller.class)
        .should()
        .resideInAnyPackage(root + ".api..", root + ".signing..web..", root + ".validator..web..");
  }

  /**
   * O catálogo da trilha não se troca: no código de produção, a única implementação de {@code
   * audit.internal.AuditEventCatalog} é o {@code StandardEventCatalog}. O catálogo livre dos testes
   * da cadeia existe só nos fontes de teste.
   */
  static ArchRule auditCatalogHasOnlyTheStandardImplementation(String root) {
    return classes()
        .that()
        .implement(root + ".audit.internal.AuditEventCatalog")
        .should()
        .haveFullyQualifiedName(root + ".audit.internal.StandardEventCatalog")
        .allowEmptyShould(true);
  }

  /**
   * A {@code privacy} não depende da {@code audit}: a dependência vai da {@code audit} para a
   * {@code privacy}, pelo gancho da destruição de chave.
   */
  static ArchRule privacyDoesNotDependOnAudit(String root) {
    return noClasses()
        .that()
        .resideInAPackage(root + ".privacy..")
        .should()
        .dependOnClassesThat()
        .resideInAPackage(root + ".audit..");
  }

  /** Regra 3: todo repositório implementa {@link TenantScoped}, salvo os listados sem tenant. */
  static ArchRule repositoriesAreTenantScoped(String root, Set<String> nonTenantRepositories) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and(describe("are repositories", ArchitectureTest::isRepository))
        .and(
            describe(
                "are not listed as repositories of tables without tenant",
                (JavaClass type) -> !nonTenantRepositories.contains(type.getName())))
        .should()
        .beAssignableTo(TenantScoped.class);
  }

  /**
   * Regra 4: quem chama audit.append e webhooks.outbox roda em transação. O método ou a classe
   * precisa de {@code @Transactional} sem {@code NEVER}, {@code NOT_SUPPORTED} nem {@code
   * SUPPORTS}, e o método transacional que faz a chamada não pode ser alcançado, por autochamadas
   * da própria classe em qualquer profundidade, a partir de um método sem transação: a autochamada
   * não passa pelo proxy do Spring.
   */
  static ArchRule auditAndOutboxRunInsideATransaction(String root) {
    return classes()
        .should(
            new ArchCondition<JavaClass>(
                "call audit append and webhooks outbox only from a @Transactional method or class "
                    + "that opens or joins a transaction, and not through a self-invocation") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getMethodCallsFromSelf());
                accesses.addAll(origin.getMethodReferencesFromSelf());
                Set<JavaCodeUnitAccess<?>> reported = new HashSet<>();
                for (JavaCodeUnitAccess<?> access : accesses) {
                  if (!needsTransaction(root, access)) {
                    continue;
                  }
                  JavaCodeUnit caller = access.getOrigin();
                  if (!runsInTransaction(caller)) {
                    events.add(
                        SimpleConditionEvent.violated(
                            access,
                            access.getDescription()
                                + " (no @Transactional that opens or joins a transaction)"));
                    continue;
                  }
                  for (JavaCodeUnitAccess<?> selfCall : transitiveSelfInvocations(caller)) {
                    if (!runsInTransaction(selfCall.getOrigin()) && reported.add(selfCall)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              selfCall,
                              selfCall.getDescription()
                                  + " (self-invocation skips the transactional proxy)"));
                    }
                  }
                }
              }
            });
  }

  /**
   * Regra do outbox, inscrição: o escritor do outbox (os tipos {@code Outbox*} da raiz de {@code
   * webhooks} e o pacote {@code webhooks.internal.outbox}) não alcança, direto ou por outras
   * classes, nenhum tipo de endpoint ou de inscrição de webhook. O escritor grava todo tipo marcado
   * pelo catálogo, haja ou não endpoint.
   */
  static ArchRule outboxWriterDoesNotReachEndpointsOrSubscriptions(String root) {
    String webhooks = root + ".webhooks";
    DescribedPredicate<JavaClass> forbidden =
        describe(
            "are webhook endpoint or subscription types",
            (JavaClass type) ->
                isUnder(webhooks, type.getPackageName())
                    && (type.getSimpleName().contains("Endpoint")
                        || type.getSimpleName().contains("Subscription")
                        || Arrays.asList(type.getPackageName().split("\\.")).stream()
                            .anyMatch(
                                part -> part.equals("endpoints") || part.equals("subscriptions"))));
    return outboxOriginsDoNotReach(
        root,
        forbidden,
        "not reach, directly or through other classes, webhook endpoints or " + "subscriptions");
  }

  /**
   * Regra do outbox, payload: o montador do payload e o escritor só recebem ids e valores já
   * mascarados. Eles não alcançam, direto ou por outras classes, nenhum tipo dos módulos que têm a
   * entidade do envelope, o signatário ou dado pessoal ({@code envelopes}, {@code signing}, {@code
   * notifications}, {@code privacy}, {@code iam} e {@code files}).
   */
  static ArchRule outboxPayloadIsBuiltOnlyFromIdsAndMaskedValues(String root) {
    DescribedPredicate<JavaClass> forbidden =
        resideInAnyPackage(
            root + ".envelopes..",
            root + ".signing..",
            root + ".notifications..",
            root + ".privacy..",
            root + ".iam..",
            root + ".files..");
    return outboxOriginsDoNotReach(
        root,
        forbidden,
        "not reach, directly or through other classes, envelope entities, signers or personal "
            + "data");
  }

  private static ArchRule outboxOriginsDoNotReach(
      String root, DescribedPredicate<JavaClass> forbidden, String description) {
    String webhooks = root + ".webhooks";
    return classes()
        .that(
            describe(
                "are the outbox writer",
                (JavaClass type) ->
                    isUnder(webhooks + ".internal.outbox", type.getPackageName())
                        || type.getPackageName().equals(webhooks)
                            && type.getSimpleName().startsWith("Outbox")))
        .should(
            new ArchCondition<JavaClass>(description) {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    if (forbidden.test(target)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin,
                              pathTo(origin, current, reachedFrom)
                                  + ": "
                                  + dependency.getDescription()));
                    } else if (isUnder(root, target.getPackageName())
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /**
   * Regra do outbox, repositório: só o escritor ({@code OutboxRows}) e a configuração que o monta
   * usam o repositório do outbox. Nenhuma outra classe chega a ele, direto ou por outras classes; o
   * caminho que passa pelo escritor é o permitido.
   */
  static ArchRule onlyTheOutboxWriterUsesTheOutboxRepository(String root) {
    String outbox = root + ".webhooks.internal.outbox";
    String repository = outbox + ".OutboxRepository";
    Set<String> allowed =
        Set.of(repository, outbox + ".OutboxRows", outbox + ".OutboxAutoConfiguration");
    return classes()
        .that(
            describe(
                "are not the outbox writer",
                (JavaClass type) ->
                    !allowed.contains(type.getName())
                        && !type.getName().startsWith(repository + "$")))
        .should(
            new ArchCondition<JavaClass>(
                "not reach the outbox repository, directly or through other classes, except "
                    + "through the outbox writer") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    if (target.getName().equals(repository)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin,
                              pathTo(origin, current, reachedFrom)
                                  + ": "
                                  + dependency.getDescription()));
                    } else if (isUnder(root, target.getPackageName())
                        && !allowed.contains(target.getName())
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /**
   * Varredura de SQL do outbox: as classes cujo arquivo compilado tem o nome da tabela {@code
   * outbox_event} em alguma constante de texto. A constante de outra classe entra no arquivo de
   * quem a usa, porque o compilador a copia. Nome de tabela montado em tempo de execução escapa da
   * varredura; quem tenta gravar assim ainda passa pelos grants do banco.
   */
  static List<String> classesNamingTheOutboxTable(JavaClasses classes) {
    byte[] table = "outbox_event".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    List<String> found = new ArrayList<>();
    for (JavaClass type : classes) {
      Optional<com.tngtech.archunit.core.domain.Source> source = type.getSource();
      if (source.isEmpty()) {
        continue;
      }
      try (var in = source.get().getUri().toURL().openStream()) {
        byte[] bytes = in.readAllBytes();
        if (indexOf(lowercase(bytes), table) >= 0) {
          found.add(type.getName());
        }
      } catch (java.io.IOException e) {
        throw new IllegalStateException("class file not readable: " + type.getName(), e);
      }
    }
    return found.stream().sorted().toList();
  }

  private static byte[] lowercase(byte[] bytes) {
    byte[] lower = bytes.clone();
    for (int i = 0; i < lower.length; i++) {
      if (lower[i] >= 'A' && lower[i] <= 'Z') {
        lower[i] = (byte) (lower[i] + 32);
      }
    }
    return lower;
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  /**
   * Regra 6, lista branca: o validator depende só de si, de {@code shared}, do JDK, do DSS, do
   * Spring web e do Thymeleaf, e do JDBC para ler a própria projeção mascarada.
   */
  static ArchRule validatorDependsOnlyOnAllowedClasses(String root) {
    DescribedPredicate<JavaClass> inAllowedPackage =
        resideInAnyPackage(
            Stream.concat(
                    Stream.of(root + ".validator..", root + ".shared.."),
                    VALIDATOR_ALLOWED_LIBRARIES.stream())
                .toArray(String[]::new));
    DescribedPredicate<JavaClass> forbidden = validatorForbiddenClasses(root);
    return classes()
        .that()
        .resideInAPackage(root + ".validator..")
        .should()
        .onlyDependOnClassesThat(
            describe(
                "are in validator, shared, the JDK, DSS, Spring web, Thymeleaf or Spring JDBC, "
                    + "and are not forbidden for the validator",
                (JavaClass type) -> {
                  JavaClass base = type.getBaseComponentType();
                  return base.isPrimitive() || inAllowedPackage.test(base) && !forbidden.test(base);
                }));
  }

  /**
   * Regra 6, transitiva: nenhuma classe que o validator alcança, direto ou por outras classes da
   * raiz, depende de privacy, files, sealing, webhooks, do job da âncora ({@code audit.anchor}),
   * KMS, keystore, storage, da porta do carimbo do tempo e do adaptador da TSA, da porta da WORM e
   * do adaptador dela, de socket ou cliente HTTP, nem chama {@code URL.openStream} ou {@code
   * URL.openConnection}.
   */
  static ArchRule validatorDoesNotReachSecretsStorageOrNetwork(String root) {
    return doesNotReachSecretsStorageOrNetwork(root, root + ".validator..");
  }

  /**
   * Regra 6 aplicada ao verificador da trilha ({@code audit.verify}): a mesma regra transitiva do
   * validator. O verificador não alcança, direto nem por outras classes da raiz, a porta do carimbo
   * do tempo, o adaptador da TSA, a porta da WORM e o adaptador dela, segredos, storage nem rede: a
   * conferência do carimbo contra o TrustStore e a comparação com a WORM rodam fora dele.
   */
  static ArchRule auditVerifierDoesNotReachStampWormOrNetwork(String root) {
    return doesNotReachSecretsStorageOrNetwork(root, root + ".audit.verify..");
  }

  private static ArchRule doesNotReachSecretsStorageOrNetwork(String root, String origins) {
    DescribedPredicate<JavaClass> forbidden = validatorForbiddenClasses(root);
    return classes()
        .that()
        .resideInAPackage(origins)
        .should(
            new ArchCondition<JavaClass>(
                "not reach, directly or through other classes, privacy, files, sealing, "
                    + "webhooks, KMS, keystore, storage, sockets, URL.openStream, "
                    + "URL.openConnection or HTTP clients") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  String path = pathTo(origin, current, reachedFrom);
                  List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                  accesses.addAll(current.getMethodCallsFromSelf());
                  accesses.addAll(current.getMethodReferencesFromSelf());
                  for (JavaCodeUnitAccess<?> access : accesses) {
                    if (opensUrl(access)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin, path + ": " + access.getDescription()));
                    }
                  }
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    if (forbidden.test(target)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin, path + ": " + dependency.getDescription()));
                    } else if (isUnder(root, target.getPackageName())
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /**
   * Regra 7: a hora atual vem só do {@link Clock} injetado. Recusa {@code now} de {@code java.time}
   * e {@code dateNow} de qualquer {@link Chronology} (ISO, Hijrah, japonesa, Minguo, budista
   * tailandesa) sem um {@link Clock} entre os argumentos (chamada ou referência de método), {@code
   * System.currentTimeMillis}, {@code new Date()} sem argumentos, {@code Calendar.getInstance}
   * (todas as sobrecargas, também pelas subclasses), os construtores de {@link GregorianCalendar}
   * sem data (sem argumentos, só zona, só idioma, ou zona e idioma) e a criação de relógio do
   * sistema ({@code Clock.systemUTC}, {@code systemDefaultZone}, {@code system}, {@code
   * tickMillis}, {@code tickSeconds}, {@code tickMinutes} e {@code InstantSource.system}) fora do
   * módulo {@code shared}, que cria o relógio único. {@code System.nanoTime} fica de fora: mede
   * duração e não dá data.
   */
  static ArchRule timeComesOnlyFromTheInjectedClock(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "read the current time only from the injected Clock, and create the system "
                    + "clock only in module shared") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                boolean inShared = origin.getPackageName().equals(root + ".shared");
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getMethodCallsFromSelf());
                accesses.addAll(origin.getMethodReferencesFromSelf());
                accesses.addAll(origin.getConstructorCallsFromSelf());
                accesses.addAll(origin.getConstructorReferencesFromSelf());
                for (JavaCodeUnitAccess<?> access : accesses) {
                  if (readsSystemTime(access) || createsSystemClock(access) && !inShared) {
                    events.add(SimpleConditionEvent.violated(access, access.getDescription()));
                  }
                }
              }
            });
  }

  /**
   * Regra 8: a camada de dados não abre cursor que sobrevive ao commit. Recusa {@code
   * Connection.setHoldability}, as sobrecargas de {@code createStatement}, {@code prepareStatement}
   * e {@code prepareCall} que recebem a holdability e o acesso ao campo {@code
   * ResultSet.HOLD_CURSORS_OVER_COMMIT}. O compilador copia o valor dessa constante como número, e
   * o uso solto dela só aparece na fonte: o {@code TenantSqlScanTest} varre as fontes atrás dela e
   * o SQL atrás do texto do cursor.
   */
  static ArchRule dataAccessOpensNoCursorThatSurvivesTheCommit(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "not set the holdability of JDBC cursors to survive the commit") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getMethodCallsFromSelf());
                accesses.addAll(origin.getMethodReferencesFromSelf());
                for (JavaCodeUnitAccess<?> access : accesses) {
                  if (setsHoldability(access)) {
                    events.add(SimpleConditionEvent.violated(access, access.getDescription()));
                  }
                }
                for (JavaFieldAccess access : origin.getFieldAccessesFromSelf()) {
                  if (access.getTargetOwner().isAssignableTo(ResultSet.class)
                      && access.getName().equals("HOLD_CURSORS_OVER_COMMIT")) {
                    events.add(SimpleConditionEvent.violated(access, access.getDescription()));
                  }
                }
              }
            });
  }

  /**
   * Regra 9: repositório de tenant fora do {@code tenancy} não abre transação por código. Nem ele,
   * nem as classes do mesmo módulo que ele alcança, direto ou por outras (classe aninhada,
   * ajudante), dependem de {@code TransactionTemplate} (ou outro {@code TransactionOperations}) ou
   * de {@code PlatformTransactionManager} (ou outro {@code TransactionManager}). Uma transação
   * aberta assim dentro do método não passa pelo interceptor, roda sem contexto e devolve vazio. A
   * transação por anotação passa pelo interceptor, que a confere.
   */
  static ArchRule tenantRepositoriesDoNotOpenTransactionsInCode(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and()
        .resideOutsideOfPackage(root + ".tenancy..")
        .and()
        .areAssignableTo(TenantScoped.class)
        .should(
            new ArchCondition<JavaClass>(
                "not reach, directly or through classes of the same module, "
                    + "TransactionOperations or TransactionManager") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                Optional<String> module = moduleOf(root, origin.getPackageName());
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    if (target.isAssignableTo(TransactionOperations.class)
                        || target.isAssignableTo(TransactionManager.class)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin,
                              pathTo(origin, current, reachedFrom)
                                  + ": "
                                  + dependency.getDescription()));
                    } else if (module.isPresent()
                        && moduleOf(root, target.getPackageName()).equals(module)
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /**
   * Regra 10: o módulo {@code iam} tira valor aleatório só do {@code SecureRandom}. Recusa
   * dependência de {@code Random}, {@code SplittableRandom}, {@code ThreadLocalRandom}, {@code
   * RandomGenerator} e {@code RandomGeneratorFactory}, a chamada a {@code Math.random} e o gerador
   * de UUIDv7 do {@code shared}, que é previsível em parte (relógio e contador).
   */
  static ArchRule iamDrawsRandomValuesOnlyFromSecureRandom(String root) {
    String uuidV7 = root + ".shared.UuidV7Generator";
    return classes()
        .that()
        .resideInAPackage(root + ".iam..")
        .should(
            new ArchCondition<JavaClass>(
                "draw random values only from SecureRandom, never from Random, SplittableRandom, "
                    + "ThreadLocalRandom, RandomGenerator, Math.random or the UUIDv7 generator") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                  String target = dependency.getTargetClass().getBaseComponentType().getName();
                  if (NON_CRYPTOGRAPHIC_RANDOM.contains(target) || target.equals(uuidV7)) {
                    events.add(SimpleConditionEvent.violated(origin, dependency.getDescription()));
                  }
                }
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getMethodCallsFromSelf());
                accesses.addAll(origin.getMethodReferencesFromSelf());
                for (JavaCodeUnitAccess<?> access : accesses) {
                  if (MATH_CLASSES.contains(access.getTargetOwner().getName())
                      && access.getName().equals("random")) {
                    events.add(SimpleConditionEvent.violated(access, access.getDescription()));
                  }
                }
              }
            });
  }

  /**
   * Regra 11: o módulo {@code iam} não depende da web nem do Spring Security. Formato, gerador e
   * comparador da chave ficam no {@code iam}; o filtro HTTP fica fora dele. Também recusa o módulo
   * {@code api} e o {@code okei-devtools}. O Spring Security entra por qualquer pacote com {@code
   * org.springframework.security} no nome, para a isca poder imitá-lo antes de ele chegar ao
   * classpath.
   */
  /**
   * Toda rota é de método de controller. As regras do corpo, da idempotência, do escopo e do
   * primeiro segmento partem dele, e uma rota funcional ou um tratador ligado pelo nome do bean
   * escaparia de todas.
   */
  static ArchRule routesComeOnlyFromControllers(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "not implement nor provide a route outside the controllers") {
              @Override
              public void check(JavaClass type, ConditionEvents events) {
                for (Class<?> route : ROUTES_OUTSIDE_CONTROLLERS) {
                  if (type.isAssignableTo(route)) {
                    events.add(
                        SimpleConditionEvent.violated(
                            type, type.getName() + " implements " + route.getName()));
                  }
                  type.getMethods().stream()
                      .filter(method -> method.getRawReturnType().isAssignableTo(route))
                      .forEach(method ->
                          events.add(
                              SimpleConditionEvent.violated(
                                  method, method.getFullName() + " returns " + route.getName())));
                }
              }
            });
  }

  static ArchRule iamDependsOnNeitherTheWebNorSpringSecurity(String root) {
    return noClasses()
        .that()
        .resideInAPackage(root + ".iam..")
        .should()
        .dependOnClassesThat()
        .resideInAnyPackage(
            "org.springframework.web..",
            "org.springframework.http..",
            "org.springframework.boot.web..",
            "..org.springframework.security..",
            "jakarta.servlet..",
            "org.apache.catalina..",
            "org.apache.tomcat..",
            root + ".api..",
            root + ".devtools..");
  }

  /**
   * Regra 12: o segredo da chave de API é comparado só pelo comparador único, com {@code
   * MessageDigest.isEqual}. No {@code iam}, nenhuma classe compara bytes por {@code Arrays} ou
   * {@code ByteBuffer} (nem o comparador); só o comparador chama {@code MessageDigest.isEqual}; e a
   * classe que recorta o texto da chave ({@code Matcher.group}) não compara texto.
   */
  static ArchRule iamComparesTheSecretOnlyInTheComparator(String root) {
    String comparator = root + "." + SECRET_COMPARATOR;
    return classes()
        .that()
        .resideInAPackage(root + ".iam..")
        .should(
            new ArchCondition<JavaClass>(
                "compare the api key secret only in the single comparator, with "
                    + "MessageDigest.isEqual, and never as bytes or text elsewhere") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                boolean isComparator =
                    origin.getName().equals(comparator)
                        || origin.getName().startsWith(comparator + "$");
                boolean cutsKeyText =
                    origin.getMethodCallsFromSelf().stream()
                        .anyMatch(call ->
                            call.getTargetOwner().getName().equals("java.util.regex.Matcher")
                                && call.getName().equals("group"));
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getMethodCallsFromSelf());
                accesses.addAll(origin.getMethodReferencesFromSelf());
                for (JavaCodeUnitAccess<?> access : accesses) {
                  String owner = access.getTargetOwner().getName();
                  String name = access.getName();
                  boolean bytes =
                      (owner.equals(Arrays.class.getName())
                              || owner.equals(java.nio.ByteBuffer.class.getName()))
                          && BYTE_COMPARISONS.contains(name);
                  boolean digest =
                      owner.equals(java.security.MessageDigest.class.getName())
                          && name.equals("isEqual")
                          && !isComparator;
                  boolean text =
                      cutsKeyText
                          && ((owner.equals(String.class.getName())
                                  && TEXT_COMPARISONS.contains(name))
                              || (owner.equals(java.util.Objects.class.getName())
                                  && name.equals("equals")));
                  if (bytes || digest || text) {
                    events.add(SimpleConditionEvent.violated(access, access.getDescription()));
                  }
                }
              }
            });
  }

  /**
   * Regra 13: todo método de controller em {@code /v1/**} declara o escopo de API exigido, com
   * {@code @PreAuthorize("hasAuthority('SCOPE_<escopo>')")}. O caminho é o do {@code
   * RequestMapping} da classe somado ao do método, inclusive pelas anotações compostas ({@code
   * GetMapping} e as outras).
   */
  static ArchRule apiControllerMethodsDeclareTheApiScope(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and()
        .areAnnotatedWith(Controller.class)
        .or()
        .resideInAPackage(root + "..")
        .and()
        .areMetaAnnotatedWith(Controller.class)
        .should(
            new ArchCondition<JavaClass>(
                "declare the api scope on every handler method under /v1 with "
                    + "@PreAuthorize(\"hasAuthority('SCOPE_<scope>')\")") {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                List<String> classPaths = mappingPaths(controller.getAnnotations());
                for (JavaMethod method : controller.getMethods()) {
                  if (!isHandler(method)) {
                    continue;
                  }
                  List<String> methodPaths = mappingPaths(method.getAnnotations());
                  if (!underV1(classPaths, methodPaths)) {
                    continue;
                  }
                  Optional<String> expression =
                      method.getAnnotations().stream()
                          .filter(a -> a.getRawType().getName().equals(PRE_AUTHORIZE))
                          .findFirst()
                          .flatMap(a -> a.get("value"))
                          .map(String::valueOf);
                  if (expression.isEmpty()
                      || !SCOPE_EXPRESSION.matcher(expression.get()).matches()) {
                    events.add(
                        SimpleConditionEvent.violated(
                            method,
                            method.getFullName()
                                + " handles /v1 without @PreAuthorize(\"hasAuthority('SCOPE_...')\")"));
                  }
                }
              }
            });
  }

  // Predicados

  /** Método com {@code RequestMapping}, direto ou por anotação composta. */
  private static boolean isHandler(JavaMethod method) {
    return method.getAnnotations().stream()
        .anyMatch(a ->
            a.getRawType().getName().equals(REQUEST_MAPPING)
                || a.getRawType().isMetaAnnotatedWith(REQUEST_MAPPING));
  }

  /**
   * Caminhos de {@code RequestMapping} (ou anotação composta) entre as anotações; vazio vira "".
   */
  private static List<String> mappingPaths(Iterable<? extends JavaAnnotation<?>> annotations) {
    List<String> paths = new ArrayList<>();
    for (JavaAnnotation<?> annotation : annotations) {
      JavaClass type = annotation.getRawType();
      if (!type.getName().equals(REQUEST_MAPPING) && !type.isMetaAnnotatedWith(REQUEST_MAPPING)) {
        continue;
      }
      for (String attribute : List.of("value", "path")) {
        annotation
            .get(attribute)
            .ifPresent(value -> {
              if (value instanceof String[] texts) {
                paths.addAll(Arrays.asList(texts));
              } else if (value instanceof Object[] texts) {
                for (Object text : texts) {
                  paths.add(String.valueOf(text));
                }
              }
            });
      }
    }
    return paths.isEmpty() ? List.of("") : paths;
  }

  private static boolean underV1(List<String> classPaths, List<String> methodPaths) {
    for (String classPath : classPaths) {
      for (String methodPath : methodPaths) {
        String path = ("/" + classPath + "/" + methodPath).replaceAll("/+", "/");
        if (path.equals("/v1") || path.equals("/v1/") || path.startsWith("/v1/")) {
          return true;
        }
      }
    }
    return false;
  }

  /** Chamada que define a holdability: o setter e as sobrecargas com o parâmetro dela. */
  private static boolean setsHoldability(JavaCodeUnitAccess<?> access) {
    if (!access.getTargetOwner().isAssignableTo(Connection.class)) {
      return false;
    }
    int parameters = access.getTarget().getRawParameterTypes().size();
    return switch (access.getName()) {
      case "setHoldability" -> true;
      case "createStatement" -> parameters == 3;
      case "prepareStatement", "prepareCall" -> parameters == 4;
      default -> false;
    };
  }

  private static boolean readsSystemTime(JavaCodeUnitAccess<?> access) {
    String owner = access.getTargetOwner().getName();
    String name = access.getName();
    List<String> parameters =
        access.getTarget().getRawParameterTypes().stream().map(JavaClass::getName).toList();
    if (name.equals("now") && owner.startsWith("java.time.")) {
      return !parameters.contains(Clock.class.getName());
    }
    if (name.equals("dateNow") && access.getTargetOwner().isAssignableTo(Chronology.class)) {
      return !parameters.contains(Clock.class.getName());
    }
    if (owner.equals(System.class.getName())) {
      return name.equals("currentTimeMillis");
    }
    if (name.equals("getInstance") && access.getTargetOwner().isAssignableTo(Calendar.class)) {
      return true;
    }
    if (owner.equals(GregorianCalendar.class.getName())
        && name.equals(JavaConstructor.CONSTRUCTOR_NAME)) {
      return CALENDAR_WITHOUT_DATE.containsAll(parameters);
    }
    return owner.equals(Date.class.getName())
        && name.equals(JavaConstructor.CONSTRUCTOR_NAME)
        && parameters.isEmpty();
  }

  private static boolean createsSystemClock(JavaCodeUnitAccess<?> access) {
    String owner = access.getTargetOwner().getName();
    String name = access.getName();
    if (owner.equals(Clock.class.getName())) {
      return SYSTEM_CLOCK_FACTORIES.contains(name);
    }
    return owner.equals(InstantSource.class.getName()) && name.equals("system");
  }

  private static Optional<String> moduleOf(String root, String packageName) {
    if (!packageName.startsWith(root + ".")) {
      return Optional.empty();
    }
    String rest = packageName.substring(root.length() + 1);
    int dot = rest.indexOf('.');
    return Optional.of(dot < 0 ? rest : rest.substring(0, dot));
  }

  static boolean isUnder(String root, String packageName) {
    return packageName.equals(root) || packageName.startsWith(root + ".");
  }

  private static boolean isInInternalOfItsModule(String root, JavaClass type) {
    return moduleOf(root, type.getPackageName())
        .map(module -> isUnder(root + "." + module + ".internal", type.getPackageName()))
        .orElse(false);
  }

  /**
   * Repositório: anotado com {@code @Repository}, com nome terminado em {@code Repository} ou que
   * usa um tipo atribuível a um tipo de acesso a banco (DAO).
   */
  static boolean isRepository(JavaClass type) {
    return type.isAnnotatedWith(Repository.class)
        || type.isMetaAnnotatedWith(Repository.class)
        || type.getSimpleName().endsWith("Repository")
        || type.getDirectDependenciesFromSelf().stream()
            .map(dependency -> dependency.getTargetClass().getBaseComponentType())
            .anyMatch(target -> DATA_ACCESS_TYPES.stream().anyMatch(target::isAssignableTo));
  }

  /**
   * Entidade: anotada com {@code @Entity} (Jakarta Persistence) ou {@code @Table} (Spring Data).
   */
  static boolean isEntity(JavaClass type) {
    return ENTITY_ANNOTATIONS.stream()
        .anyMatch(name -> type.isAnnotatedWith(name) || type.isMetaAnnotatedWith(name));
  }

  /**
   * Adaptador: classe em {@code adapters} ou classe concreta que implementa uma porta, ou seja, um
   * tipo com nome terminado em {@code Port}.
   */
  static boolean isAdapter(JavaClass type) {
    return Arrays.asList(type.getPackageName().split("\\.")).contains("adapters")
        || !type.isInterface()
            && type.getAllClassesSelfIsAssignableTo().stream()
                .anyMatch(supertype -> supertype.getSimpleName().endsWith("Port"));
  }

  private static boolean needsTransaction(String root, JavaCodeUnitAccess<?> access) {
    Optional<String> targetModule = moduleOf(root, access.getTargetOwner().getPackageName());
    String method = access.getName();
    boolean guarded =
        targetModule.equals(Optional.of("audit")) && method.equals("append")
            || targetModule.equals(Optional.of("webhooks")) && method.equals("outbox");
    return guarded
        && !targetModule.equals(moduleOf(root, access.getOriginOwner().getPackageName()));
  }

  /**
   * O {@code @Transactional} do método vale sobre o da classe. Sem nenhum dos dois, ou com {@code
   * NEVER} ou {@code NOT_SUPPORTED}, o código roda sem transação.
   */
  private static boolean runsInTransaction(JavaCodeUnit codeUnit) {
    Optional<JavaAnnotation<?>> transactional =
        transactionalOn(codeUnit.getAnnotations(), new HashSet<>())
            .or(() -> transactionalOn(codeUnit.getOwner().getAnnotations(), new HashSet<>()));
    return transactional
        .map(annotation -> annotation.get("propagation").map(ArchitectureTest::enumName))
        .map(propagation -> propagation.map(name -> !NO_TRANSACTION.contains(name)).orElse(true))
        .orElse(false);
  }

  /** Procura {@code @Transactional} direto ou como meta-anotação. */
  private static Optional<JavaAnnotation<?>> transactionalOn(
      Set<? extends JavaAnnotation<?>> annotations, Set<String> visited) {
    for (JavaAnnotation<?> annotation : annotations) {
      if (annotation.getRawType().getName().equals(Transactional.class.getName())) {
        return Optional.of(annotation);
      }
    }
    for (JavaAnnotation<?> annotation : annotations) {
      JavaClass type = annotation.getRawType();
      if (visited.add(type.getName())) {
        Optional<JavaAnnotation<?>> meta = transactionalOn(type.getAnnotations(), visited);
        if (meta.isPresent()) {
          return meta;
        }
      }
    }
    return Optional.empty();
  }

  private static String enumName(Object value) {
    return value instanceof JavaEnumConstant constant ? constant.name() : String.valueOf(value);
  }

  /** Chamadas e referências ao método vindas de outro método da mesma classe. */
  private static List<JavaCodeUnitAccess<?>> selfInvocations(JavaCodeUnit codeUnit) {
    if (!(codeUnit instanceof JavaMethod method)) {
      return List.of();
    }
    List<JavaCodeUnitAccess<?>> calls = new ArrayList<>();
    calls.addAll(method.getCallsOfSelf());
    calls.addAll(method.getReferencesToSelf());
    return calls.stream()
        .filter(call -> call.getOriginOwner().equals(method.getOwner()))
        .filter(call -> !call.getOrigin().equals(method))
        .toList();
  }

  /**
   * Autochamadas que chegam ao método, direto ou por outros métodos da mesma classe, em qualquer
   * profundidade. Um método intermediário anotado com {@code @Transactional} não interrompe a
   * cadeia: chamado pela própria instância, a anotação dele também não vale.
   */
  private static List<JavaCodeUnitAccess<?>> transitiveSelfInvocations(JavaCodeUnit codeUnit) {
    List<JavaCodeUnitAccess<?>> found = new ArrayList<>();
    Set<JavaCodeUnit> visited = new HashSet<>();
    Deque<JavaCodeUnit> queue = new ArrayDeque<>();
    visited.add(codeUnit);
    queue.add(codeUnit);
    while (!queue.isEmpty()) {
      for (JavaCodeUnitAccess<?> call : selfInvocations(queue.poll())) {
        found.add(call);
        if (visited.add(call.getOrigin())) {
          queue.add(call.getOrigin());
        }
      }
    }
    return found;
  }

  private static DescribedPredicate<JavaClass> validatorForbiddenClasses(String root) {
    return resideInAnyPackage(
            root + ".privacy..",
            root + ".files..",
            root + ".sealing..",
            root + ".webhooks..",
            root + ".audit.anchor..",
            "..keystore..",
            root + ".shared.adapters.tsa..",
            root + ".shared.adapters.worm..",
            "software.amazon.awssdk..",
            "java.net.http..",
            "javax.net..",
            "org.apache.hc..",
            "org.apache.http..",
            "okhttp3..",
            "org.springframework..client..",
            "org.springframework.web.service..",
            "eu.europa.esig.dss.service..")
        .or(assignableTo(Socket.class))
        .or(assignableTo(DatagramSocket.class))
        .or(assignableTo(URLConnection.class))
        .or(assignableTo(SocketChannel.class))
        .or(assignableTo(DatagramChannel.class))
        .or(assignableTo(AsynchronousSocketChannel.class))
        .or(
            assignableToTypeNamed(
                "KmsPort", "StoragePort", "TimestampPort", "WormPort", "NativeHTTPDataLoader"));
  }

  private static boolean opensUrl(JavaCodeUnitAccess<?> access) {
    return access.getTargetOwner().getName().equals(URL.class.getName())
        && URL_OPENING_METHODS.contains(access.getName());
  }

  private static String pathTo(
      JavaClass origin, JavaClass current, Map<JavaClass, JavaClass> reachedFrom) {
    Deque<String> names = new ArrayDeque<>();
    for (JavaClass step = current; !step.equals(origin); step = reachedFrom.get(step)) {
      names.addFirst(step.getName());
    }
    names.addFirst(origin.getName());
    return "Class <" + String.join("> via <", names) + ">";
  }

  private static DescribedPredicate<JavaClass> assignableToTypeNamed(String... simpleNames) {
    Set<String> names = Set.of(simpleNames);
    return describe(
        "are assignable to a type named " + String.join(" or ", simpleNames),
        (JavaClass type) ->
            type.getAllClassesSelfIsAssignableTo().stream()
                .anyMatch(supertype -> names.contains(supertype.getSimpleName())));
  }

  /**
   * Regra 12: só a {@code privacy} acessa o keystore. Nenhuma classe fora dela depende de classe de
   * um pacote {@code keystore}, do pacote interno de chaves da {@code privacy} ou de tipo com
   * {@code Keystore} no nome; e nenhuma classe assim fica fora da {@code privacy}.
   */
  static ArchRule onlyPrivacyAccessesTheKeystore(String root) {
    DescribedPredicate<JavaClass> keystore = keystoreClasses(root);
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "access the keystore only from module privacy, and keep keystore classes there") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (isUnder(root + ".privacy", origin.getPackageName())) {
                  return;
                }
                if (keystore.test(origin)) {
                  events.add(
                      SimpleConditionEvent.violated(
                          origin, origin.getName() + " is keystore code outside module privacy"));
                }
                for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                  JavaClass target = dependency.getTargetClass().getBaseComponentType();
                  if (keystore.test(target)) {
                    events.add(
                        SimpleConditionEvent.violated(
                            dependency,
                            dependency.getDescription() + " (keystore outside module privacy)"));
                  }
                }
              }
            });
  }

  private static DescribedPredicate<JavaClass> keystoreClasses(String root) {
    return resideInAnyPackage("..keystore..", root + ".privacy.internal.keys..")
        .or(
            describe(
                "have Keystore in the name",
                (JavaClass type) -> type.getSimpleName().contains("Keystore")));
  }

  /**
   * Regra 13: a {@code WormPort} e a {@code Jcs} ficam na raiz de {@code shared}, e toda
   * implementação da {@code WormPort} fica em {@code shared.adapters.worm}.
   */
  static ArchRule wormPortAndJcsLiveInShared(String root) {
    String shared = root + ".shared";
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "keep WormPort and Jcs at the root of shared and the WormPort adapters in "
                    + "shared.adapters.worm") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                String name = origin.getSimpleName();
                if ((name.equals("WormPort") || name.equals("Jcs"))
                    && !origin.getPackageName().equals(shared)) {
                  events.add(
                      SimpleConditionEvent.violated(
                          origin, origin.getName() + " is outside the root of shared"));
                }
                boolean implementsTheSharedPort =
                    !origin.isInterface()
                        && origin.getAllRawInterfaces().stream()
                            .anyMatch(type -> type.getName().equals(shared + ".WormPort"));
                if (implementsTheSharedPort
                    && !origin.getPackageName().equals(shared + ".adapters.worm")) {
                  events.add(
                      SimpleConditionEvent.violated(
                          origin,
                          origin.getName() + " implements WormPort outside shared.adapters.worm"));
                }
              }
            });
  }

  /**
   * Regra 14: as máquinas de estado de {@code envelopes.state} são tipos puros. Nenhuma classe do
   * pacote alcança, direto ou por outras classes da aplicação, o Spring, o JDBC, a JPA ou o módulo
   * {@code tenancy}.
   */
  static ArchRule stateMachinesArePure(String root) {
    return classes()
        .that()
        .resideInAPackage(root + ".envelopes.state..")
        .should(
            new ArchCondition<JavaClass>(
                "not reach, directly or through other classes, Spring, JDBC, JPA or tenancy") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    String name = target.getName();
                    if (name.startsWith("org.springframework.")
                        || name.startsWith("java.sql.")
                        || name.startsWith("javax.sql.")
                        || name.startsWith("jakarta.persistence.")
                        || isUnder(root + ".tenancy", target.getPackageName())) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin,
                              pathTo(origin, current, reachedFrom)
                                  + ": "
                                  + dependency.getDescription()));
                    } else if (isUnder(root, target.getPackageName())
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /**
   * Regra 15: só o componente de {@code tenancy.environment} chama a porta de storage. Nenhuma
   * classe fora dele, dos adaptadores de {@code files} e da própria porta alcança, direto ou por
   * outras classes da aplicação, um tipo atribuível à {@code StoragePort} de {@code files}. A busca
   * para no componente: quem passa por ele recebe o ambiente do escopo.
   */
  static ArchRule storagePortOnlyThroughTheEnvironmentComponent(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "reach the StoragePort, directly or through other classes, only through "
                    + "tenancy.environment") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (mayReachTheStoragePort(root, origin)) {
                  return;
                }
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    if (isStoragePort(root, target)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin,
                              pathTo(origin, current, reachedFrom)
                                  + ": "
                                  + dependency.getDescription()));
                    } else if (isUnder(root, target.getPackageName())
                        && !mayReachTheStoragePort(root, target)
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /** A porta de storage de {@code files} ou um tipo que a implementa. */
  private static boolean isStoragePort(String root, JavaClass type) {
    return type.getAllClassesSelfIsAssignableTo().stream()
        .anyMatch(supertype -> supertype.getName().equals(root + ".files.StoragePort"));
  }

  /**
   * Quem pode depender da porta: o componente de {@code tenancy.environment}, os adaptadores de
   * {@code files} (implementação e configuração) e a própria porta.
   */
  private static boolean mayReachTheStoragePort(String root, JavaClass type) {
    return isUnder(root + ".tenancy.environment", type.getPackageName())
        || isUnder(root + ".files.adapters", type.getPackageName())
        || type.getName().equals(root + ".files.StoragePort");
  }

  /**
   * Regra 16: a chave do signatário não sai da {@code privacy}. Fora dela, nenhuma classe depende
   * de {@code SignerSubkeys}, {@code GeneratedDataKey}, {@code KmsPort} nem do pacote {@code
   * privacy.internal}, chama {@code KeyService.subkeys} ou constrói {@code TrailHmac}, {@code
   * FieldCrypto} ou {@code ImageCrypto} (chamada ou referência ao construtor): os três serviços
   * chegam como beans montados pela {@code privacy}. O {@code KeyService.create} continua livre,
   * porque a criação do signatário cria a chave.
   */
  static ArchRule keyMaterialStaysInPrivacy(String root) {
    String privacy = root + ".privacy";
    Set<String> keyTypes =
        Set.of(privacy + ".SignerSubkeys", privacy + ".GeneratedDataKey", privacy + ".KmsPort");
    Set<String> cryptoServices =
        Set.of(
            privacy + ".crypto.TrailHmac",
            privacy + ".crypto.FieldCrypto",
            privacy + ".crypto.ImageCrypto");
    return classes()
        .should(
            new ArchCondition<JavaClass>(
                "keep signer subkeys, data keys, the KMS, privacy.internal, KeyService.subkeys "
                    + "and the construction of the crypto services inside module privacy") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (!isUnder(root, origin.getPackageName())
                    || isUnder(privacy, origin.getPackageName())) {
                  return;
                }
                for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                  JavaClass target = dependency.getTargetClass().getBaseComponentType();
                  if (keyTypes.contains(target.getName())
                      || isUnder(privacy + ".internal", target.getPackageName())) {
                    events.add(
                        SimpleConditionEvent.violated(
                            dependency,
                            dependency.getDescription()
                                + " (key material outside module privacy)"));
                  }
                }
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getMethodCallsFromSelf());
                accesses.addAll(origin.getMethodReferencesFromSelf());
                accesses.addAll(origin.getConstructorCallsFromSelf());
                accesses.addAll(origin.getConstructorReferencesFromSelf());
                for (JavaCodeUnitAccess<?> access : accesses) {
                  String owner = access.getTargetOwner().getName();
                  boolean subkeys =
                      owner.equals(privacy + ".KeyService") && access.getName().equals("subkeys");
                  boolean construction =
                      cryptoServices.contains(owner) && access.getName().equals("<init>");
                  if (subkeys || construction) {
                    events.add(
                        SimpleConditionEvent.violated(
                            access,
                            access.getDescription()
                                + (subkeys
                                    ? " (signer subkeys outside module privacy)"
                                    : " (crypto service built outside module privacy)")));
                  }
                }
              }
            });
  }

  /**
   * Regra 17: só a ferramenta de operação ({@code ops.cli}) troca o escopo de tenant dentro da
   * transação. Nenhuma classe fora de {@code ops.cli} chama {@code TenantContext.switchScope}
   * (chamada ou referência de método), direto, dentro de uma lambda, por outras classes da raiz em
   * qualquer número de saltos nem por interface injetada: a busca desce de cada interface ou classe
   * abstrata alcançada às implementações dela na raiz. A busca não entra em {@code ops.cli}; quem
   * depende de {@code ops.cli} cai na regra 18.
   */
  static ArchRule onlyTheOpsToolSwitchesTheTenantScope(String root) {
    String opsCli = root + ".ops.cli";
    String tenantContext = root + ".tenancy.TenantContext";
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "call TenantContext.switchScope, directly, in a lambda, through other classes or"
                    + " through injected interfaces, only from ops.cli") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (isUnder(opsCli, origin.getPackageName())) {
                  return;
                }
                forEachReachedAccess(
                    root,
                    origin,
                    type -> isUnder(opsCli, type.getPackageName()),
                    access -> callsMethodOf(access, tenantContext, "switchScope"),
                    (path, access) ->
                        events.add(
                            SimpleConditionEvent.violated(
                                origin, path + ": " + access.getDescription())));
              }
            });
  }

  /**
   * Regra 22: nenhum tratador de job suspende a transação do job. Com {@code NOT_SUPPORTED}, a
   * transação fica parada e a conexão dela continua emprestada durante a chamada externa. A busca
   * parte de cada classe que implementa {@code ops.TypedJobHandler}, segue as classes da raiz em
   * qualquer número de saltos e desce de cada tipo alcançado aos subtipos dele. Os tratadores são a
   * exceção: a busca lê as interfaces e as bases do tratador, sem descer aos outros. Recusa:
   *
   * <ul>
   *   <li>anotação de método ou de classe com um atributo {@code NOT_SUPPORTED}, dado no uso ou no
   *       padrão, nela ou numa anotação que a compõe. Com {@code @AliasFor}, o valor fica na
   *       anotação composta, e não no {@code @Transactional};
   *   <li>definição de transação própria, que implementa {@code getPropagationBehavior};
   *   <li>o uso da constante {@code Propagation.NOT_SUPPORTED} em código;
   *   <li>a propagação escolhida por código, por {@code setPropagationBehavior}, {@code
   *       setPropagationBehaviorName} ou pelo construtor de {@code DefaultTransactionDefinition}
   *       que recebe o número. O compilador copia a constante, e a regra não vê qual valor foi: por
   *       isso recusa todos.
   * </ul>
   */
  static ArchRule jobHandlersDoNotSuspendTheTransaction(String root) {
    String handler = root + ".ops.TypedJobHandler";
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "not suspend the job transaction, directly, through other classes or through"
                    + " injected interfaces, when they are job handlers") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (origin.isInterface() || !isSubtypeOf(origin, handler)) {
                  return;
                }
                forEachReachedClass(
                    root,
                    origin,
                    type -> false,
                    // De uma interface ou base de tratador a busca chegaria aos outros tratadores.
                    type -> !isSubtypeOf(type, handler),
                    (path, type) -> {
                      for (String suspension : transactionSuspensions(type)) {
                        events.add(SimpleConditionEvent.violated(origin, path + ": " + suspension));
                      }
                    });
              }
            });
  }

  /**
   * Quem pode registrar uma sincronização ao alcance de um tratador de três fases, com o motivo:
   * por que o callback não lança exceção com dado do tratador. Lista fixa; entrada nova passa por
   * revisão.
   */
  static final Map<String, String> SYNCHRONIZATIONS_WITH_A_REASON =
      Map.of(
          ROOT + ".tenancy.internal.OpenedContexts",
          "o Marker solta a marca do escopo em suspend, beforeCompletion e afterCompletion com"
              + " unbindResourceIfPossible, que não lança; o resume liga a marca de volta depois de"
              + " a transação interna ter soltado a dela. Nenhum deles recebe dado do tratador, e o"
              + " escopo, a única coisa que guardam, tem o texto fixo TenantScope[redacted]");

  /**
   * Regra 23: o tratador de três fases e tudo o que ele alcança não registram sincronização de
   * transação. O Spring registra no log a exceção de {@code beforeCompletion} e de {@code
   * afterCompletion} com a mensagem e a causa, fora do {@code JobRunner}, e ela pode trazer o valor
   * da primeira fase. A busca é a da regra 22, a partir de quem implementa {@code
   * ops.PhasedJobHandler}. Recusa, em cada classe alcançada:
   *
   * <ul>
   *   <li>a chamada ou a referência a {@code registerSynchronization};
   *   <li>a classe que implementa {@code TransactionSynchronization};
   *   <li>a criação de uma, inclusive de biblioteca.
   * </ul>
   *
   * <p>A classe da lista, com as internas dela, fica de fora, e a busca segue por ela. A lista é
   * conferida mesmo sem tratador: a entrada sem motivo e a que já não registra nada são recusadas.
   */
  static ArchRule phasedHandlersRegisterNoSynchronization(
      String root, Map<String, String> allowed) {
    String handler = root + ".ops.TypedJobHandler";
    String phased = root + ".ops.PhasedJobHandler";
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "not register a transaction synchronization, directly, through other classes or"
                    + " through injected interfaces, when they are three-phase job handlers") {

              private final Set<String> unused = new java.util.TreeSet<>();

              @Override
              public void init(java.util.Collection<JavaClass> all) {
                unused.clear();
                unused.addAll(allowed.keySet());
                for (JavaClass type : all) {
                  if (!synchronizations(type).isEmpty()) {
                    unused.removeIf(entry -> isEntry(entry, type));
                  }
                }
              }

              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (origin.isInterface() || !isSubtypeOf(origin, phased)) {
                  return;
                }
                forEachReachedClass(
                    root,
                    origin,
                    type -> false,
                    type -> !isSubtypeOf(type, handler),
                    (path, type) -> {
                      if (allowed.keySet().stream().anyMatch(entry -> isEntry(entry, type))) {
                        return;
                      }
                      for (String found : synchronizations(type)) {
                        events.add(SimpleConditionEvent.violated(origin, path + ": " + found));
                      }
                    });
              }

              @Override
              public void finish(ConditionEvents events) {
                for (String entry : unused) {
                  events.add(SimpleConditionEvent.violated(entry, "unused entry <" + entry + ">"));
                }
                allowed.forEach((entry, reason) -> {
                  if (reason.isBlank()) {
                    events.add(
                        SimpleConditionEvent.violated(
                            entry, "entry <" + entry + "> without a reason"));
                  }
                });
              }
            });
  }

  /**
   * Regra 24: nenhum método é {@code @TransactionalEventListener}, direto ou por anotação composta.
   * O Spring o chama numa fase da transação de quem publicou o evento, e a exceção dele vai para o
   * log com a mensagem e a causa. A regra 23 não o alcança: quem publica não depende de quem ouve.
   */
  static ArchRule noTransactionalEventListener(String root) {
    return noMethods()
        .that()
        .areDeclaredInClassesThat()
        .resideInAPackage(root + "..")
        .should()
        .beMetaAnnotatedWith(TransactionalEventListener.class);
  }

  /**
   * Regra 25: o mesmo da regra 24, escrito por código. Nenhuma classe depende de {@code
   * TransactionalApplicationListener}: não o implementa, não usa nem estende o adaptador dele e não
   * chama {@code forPayload}.
   */
  static ArchRule noTransactionalApplicationListener(String root) {
    return noClasses()
        .that()
        .resideInAPackage(root + "..")
        .should()
        .dependOnClassesThat()
        .areAssignableTo(TransactionalApplicationListener.class);
  }

  private static boolean isEntry(String entry, JavaClass type) {
    return type.getName().equals(entry) || type.getName().startsWith(entry + "$");
  }

  /** Os pontos da classe que registram, implementam ou criam uma sincronização de transação. */
  private static List<String> synchronizations(JavaClass type) {
    List<String> found = new ArrayList<>();
    if (type.isAssignableTo(TransactionSynchronization.class)) {
      found.add("implements TransactionSynchronization");
    }
    List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
    accesses.addAll(type.getMethodCallsFromSelf());
    accesses.addAll(type.getMethodReferencesFromSelf());
    accesses.addAll(type.getConstructorCallsFromSelf());
    accesses.addAll(type.getConstructorReferencesFromSelf());
    for (JavaCodeUnitAccess<?> access : accesses) {
      boolean registers =
          access.getName().equals("registerSynchronization")
              && access.getTargetOwner().isAssignableTo(TransactionSynchronizationManager.class);
      boolean creates =
          access.getName().equals("<init>")
              && access.getTargetOwner().isAssignableTo(TransactionSynchronization.class);
      if (registers || creates) {
        found.add(access.getDescription());
      }
    }
    return found;
  }

  static boolean isSubtypeOf(JavaClass type, String supertype) {
    return type.getAllClassesSelfIsAssignableTo().stream()
        .anyMatch(candidate -> candidate.getName().equals(supertype));
  }

  /** Os pontos da classe que suspendem a transação, ou que escolhem a propagação por código. */
  private static List<String> transactionSuspensions(JavaClass type) {
    List<String> found = new ArrayList<>();
    if (carriesNotSupported(type.getAnnotations(), new HashSet<>())) {
      found.add("class annotated with NOT_SUPPORTED");
    }
    for (JavaCodeUnit unit : type.getCodeUnits()) {
      if (carriesNotSupported(unit.getAnnotations(), new HashSet<>())) {
        found.add(unit.getFullName() + " annotated with NOT_SUPPORTED");
      }
      if (unit.getName().equals("getPropagationBehavior")
          && type.isAssignableTo(TransactionDefinition.class)) {
        found.add(unit.getFullName() + " chooses the propagation");
      }
    }
    for (JavaFieldAccess access : type.getFieldAccessesFromSelf()) {
      if (access.getTargetOwner().getName().equals(Propagation.class.getName())
          && access.getName().equals(Propagation.NOT_SUPPORTED.name())) {
        found.add(access.getDescription());
      }
    }
    List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
    accesses.addAll(type.getMethodCallsFromSelf());
    accesses.addAll(type.getMethodReferencesFromSelf());
    accesses.addAll(type.getConstructorCallsFromSelf());
    accesses.addAll(type.getConstructorReferencesFromSelf());
    for (JavaCodeUnitAccess<?> access : accesses) {
      boolean setter =
          access.getName().equals("setPropagationBehavior")
              || access.getName().equals("setPropagationBehaviorName");
      boolean constructor =
          access.getName().equals("<init>")
              && access.getTargetOwner().isAssignableTo(DefaultTransactionDefinition.class)
              && access.getTarget().getRawParameterTypes().stream()
                  .anyMatch(parameter -> parameter.getName().equals("int"));
      if (setter || constructor) {
        found.add(access.getDescription());
      }
    }
    return found;
  }

  /** Se a anotação, ou uma que a compõe, tem o valor em algum atributo, dado ou padrão. */
  private static boolean carriesNotSupported(
      Set<? extends JavaAnnotation<?>> annotations, Set<String> visited) {
    for (JavaAnnotation<?> annotation : annotations) {
      if (annotation.getProperties().values().stream()
          .anyMatch(value ->
              value instanceof JavaEnumConstant constant
                  && constant.name().equals(Propagation.NOT_SUPPORTED.name()))) {
        return true;
      }
      JavaClass type = annotation.getRawType();
      if (visited.add(type.getName()) && carriesNotSupported(type.getAnnotations(), visited)) {
        return true;
      }
    }
    return false;
  }

  /** Chamada ou referência a um método com o nome, num tipo atribuível ao tipo dado. */
  private static boolean callsMethodOf(
      JavaCodeUnitAccess<?> access, String ownerType, String method) {
    return access.getName().equals(method)
        && access.getTargetOwner().getAllClassesSelfIsAssignableTo().stream()
            .anyMatch(type -> type.getName().equals(ownerType));
  }

  /**
   * Percorre as classes da raiz que a origem alcança por dependência, descendo de cada interface ou
   * classe abstrata às implementações dela na raiz, e entrega cada chamada ou referência de método
   * que casa com o predicado, com o caminho até a classe que a faz. Lambdas ficam em métodos
   * sintéticos da própria classe e entram nas chamadas dela. A busca não entra nas classes do
   * predicado {@code stop}.
   */
  private static void forEachReachedAccess(
      String root,
      JavaClass origin,
      java.util.function.Predicate<JavaClass> stop,
      java.util.function.Predicate<JavaCodeUnitAccess<?>> matches,
      java.util.function.BiConsumer<String, JavaCodeUnitAccess<?>> found) {
    forEachReachedClass(
        root,
        origin,
        stop,
        type ->
            type.isInterface()
                || type.getModifiers()
                    .contains(com.tngtech.archunit.core.domain.JavaModifier.ABSTRACT),
        (path, current) -> {
          List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
          accesses.addAll(current.getMethodCallsFromSelf());
          accesses.addAll(current.getMethodReferencesFromSelf());
          for (JavaCodeUnitAccess<?> access : accesses) {
            if (matches.test(access)) {
              found.accept(path, access);
            }
          }
        });
  }

  /**
   * O percurso de {@link #forEachReachedAccess}: entrega a origem e cada classe alcançada. De um
   * tipo aceito por {@code descend}, segue também para os subtipos.
   */
  static void forEachReachedClass(
      String root,
      JavaClass origin,
      java.util.function.Predicate<JavaClass> stop,
      java.util.function.Predicate<JavaClass> descend,
      java.util.function.BiConsumer<String, JavaClass> reached) {
    Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
    Deque<JavaClass> queue = new ArrayDeque<>();
    reachedFrom.put(origin, origin);
    queue.add(origin);
    while (!queue.isEmpty()) {
      JavaClass current = queue.poll();
      reached.accept(pathTo(origin, current, reachedFrom), current);
      List<JavaClass> next = new ArrayList<>();
      for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
        next.add(dependency.getTargetClass().getBaseComponentType());
      }
      if (descend.test(current)) {
        next.addAll(current.getAllSubclasses());
      }
      for (JavaClass target : next) {
        if (isUnder(root, target.getPackageName())
            && !stop.test(target)
            && !reachedFrom.containsKey(target)) {
          reachedFrom.put(target, current);
          queue.add(target);
        }
      }
    }
  }

  /**
   * Regra 18: nenhuma classe fora de {@code ops.cli} alcança {@code ops.cli}, direto ou por outras
   * classes da raiz em qualquer número de saltos. A ferramenta de operação depende dos módulos, e
   * nenhum módulo depende dela.
   */
  static ArchRule nothingDependsOnTheOpsTool(String root) {
    String opsCli = root + ".ops.cli";
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "not reach ops.cli, directly or through other classes, from outside ops.cli") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (isUnder(opsCli, origin.getPackageName())) {
                  return;
                }
                Map<JavaClass, JavaClass> reachedFrom = new LinkedHashMap<>();
                Deque<JavaClass> queue = new ArrayDeque<>();
                reachedFrom.put(origin, origin);
                queue.add(origin);
                while (!queue.isEmpty()) {
                  JavaClass current = queue.poll();
                  for (Dependency dependency : current.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    if (isUnder(opsCli, target.getPackageName())) {
                      events.add(
                          SimpleConditionEvent.violated(
                              origin,
                              pathTo(origin, current, reachedFrom)
                                  + ": "
                                  + dependency.getDescription()));
                    } else if (isUnder(root, target.getPackageName())
                        && !reachedFrom.containsKey(target)) {
                      reachedFrom.put(target, current);
                      queue.add(target);
                    }
                  }
                }
              }
            });
  }

  /** Regra 19: {@code ops.cli} não usa o pacote {@code internal} de outro módulo. */
  static ArchRule opsToolUsesNoInternalOfAnotherModule(String root) {
    String opsCli = root + ".ops.cli";
    return classes()
        .that()
        .resideInAPackage(opsCli + "..")
        .should(
            new ArchCondition<JavaClass>("not use the internal package of another module") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                  JavaClass target = dependency.getTargetClass().getBaseComponentType();
                  Optional<String> module = moduleOf(root, target.getPackageName());
                  if (module.isPresent()
                      && !module.get().equals("ops")
                      && isUnder(
                          root + "." + module.get() + ".internal", target.getPackageName())) {
                    events.add(
                        SimpleConditionEvent.violated(
                            dependency,
                            dependency.getDescription()
                                + " (internal of module "
                                + module.get()
                                + ")"));
                  }
                }
              }
            });
  }

  /**
   * Regra 20: toda classe com {@code main} de linha de comando está na lista fixa: a aplicação e a
   * ferramenta de operação.
   */
  static ArchRule onlyTheListedClassesHaveAMain(String root, Set<String> allowed) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>("have a command line main only if listed") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (hasMain(origin) && !allowed.contains(origin.getName())) {
                  events.add(
                      SimpleConditionEvent.violated(
                          origin, origin.getName() + " has a main outside the fixed list"));
                }
              }
            });
  }

  private static boolean hasMain(JavaClass type) {
    return type.getMethods().stream().anyMatch(ArchitectureTest::isMain);
  }

  private static boolean isMain(JavaCodeUnit unit) {
    return unit.getName().equals("main")
        && unit.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.STATIC)
        && unit.getRawParameterTypes().size() == 1
        && unit.getRawParameterTypes().getFirst().getName().equals(String[].class.getName());
  }

  /**
   * Regra 21: o código de {@code ops.cli} e todo {@code main} de linha de comando não declaram ator
   * por conta própria ({@code ActorContext}, {@code AuditActor.platform}, o construtor de {@code
   * AuditActor} ou {@code ActorType.PLATFORM}) e só chegam ao {@code AuditTrail.append} por um
   * método que passa pela {@code OperatorIdentity}. A busca é por método: segue as chamadas e as
   * referências de método em qualquer número de saltos, desce dos métodos de interface ou abstratos
   * às implementações na raiz, e enxerga a lambda, cujas chamadas o ArchUnit atribui ao método que
   * a contém. A busca não entra na {@code OperatorIdentity}, que declara o ator, nem no módulo
   * {@code audit}, que é o próprio mecanismo do ator e da trilha e compara o tipo do ator.
   */
  static ArchRule opsToolDeclaresNoActorAndAppendsOnlyThroughTheOperatorIdentity(String root) {
    String identity = root + ".iam.operator.OperatorIdentity";
    String audit = root + ".audit";
    String opsCli = root + ".ops.cli";
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "declare no actor and reach audit append only through the OperatorIdentity,"
                    + " from ops.cli and from every command line main") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                List<JavaCodeUnit> starts =
                    isUnder(opsCli, origin.getPackageName())
                        ? List.copyOf(origin.getCodeUnits())
                        : origin.getMethods().stream()
                            .filter(ArchitectureTest::isMain)
                            .map(JavaCodeUnit.class::cast)
                            .toList();
                Set<String> reported = new HashSet<>();
                for (JavaCodeUnit start : starts) {
                  walkCodeUnits(
                      root,
                      start,
                      unit ->
                          unit.getOwner().getName().equals(identity)
                              || isUnder(audit, unit.getOwner().getPackageName()),
                      unit -> declaredActors(root, unit),
                      (path, description) -> {
                        if (reported.add(path + description)) {
                          events.add(
                              SimpleConditionEvent.violated(
                                  origin,
                                  "Class <" + origin.getName() + "> " + path + ": " + description));
                        }
                      });
                  walkCodeUnits(
                      root,
                      start,
                      unit ->
                          callsIdentity(unit, identity)
                              || isUnder(audit, unit.getOwner().getPackageName()),
                      unit ->
                          appendCalls(root, unit).stream()
                              .map(access ->
                                  access.getDescription() + " (outside the OperatorIdentity)")
                              .toList(),
                      (path, description) -> {
                        if (reported.add(path + description)) {
                          events.add(
                              SimpleConditionEvent.violated(
                                  origin,
                                  "Class <" + origin.getName() + "> " + path + ": " + description));
                        }
                      });
                }
              }
            });
  }

  private static boolean callsIdentity(JavaCodeUnit unit, String identity) {
    return unit.getMethodCallsFromSelf().stream()
            .anyMatch(call ->
                call.getTargetOwner().getName().equals(identity)
                    && (call.getName().equals("call") || call.getName().equals("run")))
        || unit.getMethodReferencesFromSelf().stream()
            .anyMatch(reference -> reference.getTargetOwner().getName().equals(identity));
  }

  private static List<JavaCodeUnitAccess<?>> appendCalls(String root, JavaCodeUnit unit) {
    List<JavaCodeUnitAccess<?>> found = new ArrayList<>();
    List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
    accesses.addAll(unit.getMethodCallsFromSelf());
    accesses.addAll(unit.getMethodReferencesFromSelf());
    for (JavaCodeUnitAccess<?> access : accesses) {
      if (callsMethodOf(access, root + ".audit.AuditTrail", "append")) {
        found.add(access);
      }
    }
    return found;
  }

  /** Declarações de ator feitas no método: chamada, referência ou acesso à constante. */
  private static List<String> declaredActors(String root, JavaCodeUnit unit) {
    String context = root + ".audit.ActorContext";
    String actor = root + ".audit.AuditActor";
    String type = root + ".audit.ActorType";
    List<String> found = new ArrayList<>();
    List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
    accesses.addAll(unit.getMethodCallsFromSelf());
    accesses.addAll(unit.getMethodReferencesFromSelf());
    accesses.addAll(unit.getConstructorCallsFromSelf());
    accesses.addAll(unit.getConstructorReferencesFromSelf());
    for (JavaCodeUnitAccess<?> access : accesses) {
      String owner = access.getTargetOwner().getName();
      String name = access.getName();
      if (owner.equals(context) && (name.equals("call") || name.equals("run"))
          || owner.equals(actor) && (name.equals("platform") || name.equals("<init>"))) {
        found.add(access.getDescription() + " (declares an actor)");
      }
    }
    for (JavaFieldAccess access : unit.getFieldAccesses()) {
      if (access.getTargetOwner().getName().equals(type) && access.getName().equals("PLATFORM")) {
        found.add(access.getDescription() + " (declares the platform actor)");
      }
    }
    return found;
  }

  /**
   * Percorre os métodos que o método inicial alcança na raiz (chamadas, referências e as
   * implementações dos métodos de interface ou abstratos) e entrega o que o detector achar em cada
   * um, com o caminho. Não entra nos métodos do predicado {@code stop}, nem no inicial quando ele
   * mesmo casa com o predicado.
   */
  private static void walkCodeUnits(
      String root,
      JavaCodeUnit start,
      java.util.function.Predicate<JavaCodeUnit> stop,
      java.util.function.Function<JavaCodeUnit, List<String>> detector,
      java.util.function.BiConsumer<String, String> found) {
    if (stop.test(start)) {
      return;
    }
    Map<JavaCodeUnit, JavaCodeUnit> reachedFrom = new LinkedHashMap<>();
    Deque<JavaCodeUnit> queue = new ArrayDeque<>();
    reachedFrom.put(start, start);
    queue.add(start);
    while (!queue.isEmpty()) {
      JavaCodeUnit current = queue.poll();
      for (String description : detector.apply(current)) {
        found.accept(unitPath(start, current, reachedFrom), description);
      }
      for (JavaCodeUnit target : calledCodeUnits(root, current)) {
        if (!stop.test(target) && !reachedFrom.containsKey(target)) {
          reachedFrom.put(target, current);
          queue.add(target);
        }
      }
    }
  }

  private static Set<JavaCodeUnit> calledCodeUnits(String root, JavaCodeUnit unit) {
    Set<JavaCodeUnit> targets = new java.util.LinkedHashSet<>();
    List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
    accesses.addAll(unit.getMethodCallsFromSelf());
    accesses.addAll(unit.getMethodReferencesFromSelf());
    accesses.addAll(unit.getConstructorCallsFromSelf());
    accesses.addAll(unit.getConstructorReferencesFromSelf());
    for (JavaCodeUnitAccess<?> access : accesses) {
      JavaClass owner = access.getTargetOwner();
      if (!isUnder(root, owner.getPackageName())) {
        continue;
      }
      String[] parameters =
          access.getTarget().getRawParameterTypes().stream()
              .map(JavaClass::getName)
              .toArray(String[]::new);
      owner
          .tryGetCodeUnitWithParameterTypeNames(access.getName(), List.of(parameters))
          .ifPresent(targets::add);
      for (JavaClass subclass : owner.getAllSubclasses()) {
        if (isUnder(root, subclass.getPackageName())) {
          subclass
              .tryGetCodeUnitWithParameterTypeNames(access.getName(), List.of(parameters))
              .ifPresent(targets::add);
        }
      }
    }
    return targets;
  }

  private static String unitPath(
      JavaCodeUnit start, JavaCodeUnit current, Map<JavaCodeUnit, JavaCodeUnit> reachedFrom) {
    Deque<String> names = new ArrayDeque<>();
    for (JavaCodeUnit step = current; !step.equals(start); step = reachedFrom.get(step)) {
      names.addFirst(step.getFullName());
    }
    names.addFirst(start.getFullName());
    return "<" + String.join("> via <", names) + ">";
  }

  // Código de produção

  /**
   * Regra 26: a conferência dos gatilhos do banco principal ({@code ops.internal.guard}) lê só o
   * catálogo. Da aplicação, usa o próprio pacote, o gauge da última conclusão e a lista fixa dos
   * papéis; nenhum repositório, módulo de negócio ou contexto de tenant. O SQL do próprio pacote
   * fica com o {@code TenantSqlScanTest}.
   */
  static ArchRule triggerGuardUsesNothingThatReadsTables(String root) {
    String guard = root + ".ops.internal.guard";
    Set<String> allowed =
        Set.of(root + ".shared.LastSuccessGauge", root + ".shared.ExpectedRoleMemberships");
    return classes()
        .that()
        .resideInAPackage(guard)
        .should()
        .onlyDependOnClassesThat(
            describe(
                "are outside the application, in the guard package or in the fixed list",
                (JavaClass type) -> {
                  JavaClass target = type.getBaseComponentType();
                  return !isUnder(root, target.getPackageName())
                      || target.getPackageName().equals(guard)
                      || allowed.contains(target.getName());
                }));
  }

  /**
   * Regra 27: só a conferência usa a lista fixa dos gatilhos ({@code MainTriggers}). A lista traz o
   * nome de tabelas que uma regra reserva a um repositório, e passa por ela por não chegar ao JDBC;
   * outra classe que a lesse abriria esse caminho.
   */
  static ArchRule onlyTheTriggerGuardUsesTheListOfTriggers(String root) {
    String guard = root + ".ops.internal.guard";
    String list = guard + ".MainTriggers";
    return noClasses()
        .that()
        .resideOutsideOfPackage(guard)
        .should()
        .dependOnClassesThat(
            describe(
                "are the list of the trigger guard",
                (JavaClass type) -> {
                  String name = type.getName();
                  return name.equals(list) || name.startsWith(list + "$");
                }));
  }

  static Stream<Named<ArchRule>> productionRules() {
    return Stream.of(
        Named.of("module boundaries", modulesUseOnlyThePublicInterfaceOfOtherModules(ROOT)),
        Named.of(
            "repositories and entities in internal", repositoriesAndEntitiesStayInternal(ROOT)),
        Named.of("controllers", controllersOnlyInApiAndWebPackages(ROOT)),
        Named.of(
            "tenant repositories",
            repositoriesAreTenantScoped(ROOT, NON_TENANT_REPOSITORIES.keySet())),
        Named.of("transactions", auditAndOutboxRunInsideATransaction(ROOT)),
        Named.of(
            "outbox without endpoints", outboxWriterDoesNotReachEndpointsOrSubscriptions(ROOT)),
        Named.of("outbox payload", outboxPayloadIsBuiltOnlyFromIdsAndMaskedValues(ROOT)),
        Named.of("outbox repository", onlyTheOutboxWriterUsesTheOutboxRepository(ROOT)),
        Named.of("validator allowlist", validatorDependsOnlyOnAllowedClasses(ROOT)),
        Named.of("validator transitive", validatorDoesNotReachSecretsStorageOrNetwork(ROOT)),
        Named.of("audit verifier transitive", auditVerifierDoesNotReachStampWormOrNetwork(ROOT)),
        Named.of("injected clock", timeComesOnlyFromTheInjectedClock(ROOT)),
        Named.of("keystore only in privacy", onlyPrivacyAccessesTheKeystore(ROOT)),
        Named.of("privacy without audit", privacyDoesNotDependOnAudit(ROOT)),
        Named.of(
            "audit catalog not replaceable", auditCatalogHasOnlyTheStandardImplementation(ROOT)),
        Named.of("key material only in privacy", keyMaterialStaysInPrivacy(ROOT)),
        Named.of("WORM and JCS in shared", wormPortAndJcsLiveInShared(ROOT)),
        Named.of("holdable cursors", dataAccessOpensNoCursorThatSurvivesTheCommit(ROOT)),
        Named.of(
            "tenant repositories without programmatic transactions",
            tenantRepositoriesDoNotOpenTransactionsInCode(ROOT)),
        Named.of("iam random values", iamDrawsRandomValuesOnlyFromSecureRandom(ROOT)),
        Named.of("iam without web", iamDependsOnNeitherTheWebNorSpringSecurity(ROOT)),
        Named.of("iam secret comparison", iamComparesTheSecretOnlyInTheComparator(ROOT)),
        Named.of("api scope per method", apiControllerMethodsDeclareTheApiScope(ROOT)),
        Named.of("pure state machines", stateMachinesArePure(ROOT)),
        Named.of(
            "storage only through the environment component",
            storagePortOnlyThroughTheEnvironmentComponent(ROOT)),
        Named.of("scope switch only in ops.cli", onlyTheOpsToolSwitchesTheTenantScope(ROOT)),
        Named.of("nothing depends on ops.cli", nothingDependsOnTheOpsTool(ROOT)),
        Named.of(
            "ops.cli without internal of other modules",
            opsToolUsesNoInternalOfAnotherModule(ROOT)),
        Named.of(
            "job handlers without suspended transaction",
            jobHandlersDoNotSuspendTheTransaction(ROOT)),
        Named.of(
            "three-phase handlers without transaction synchronization",
            phasedHandlersRegisterNoSynchronization(ROOT, SYNCHRONIZATIONS_WITH_A_REASON)),
        Named.of("no transactional event listener", noTransactionalEventListener(ROOT)),
        Named.of("no transactional application listener", noTransactionalApplicationListener(ROOT)),
        Named.of("command line mains", onlyTheListedClassesHaveAMain(ROOT, MAIN_CLASSES)),
        Named.of("trigger guard only on the catalog", triggerGuardUsesNothingThatReadsTables(ROOT)),
        Named.of("trigger list only in the guard", onlyTheTriggerGuardUsesTheListOfTriggers(ROOT)),
        Named.of(
            "ops.cli actor only through the operator identity",
            opsToolDeclaresNoActorAndAppendsOnlyThroughTheOperatorIdentity(ROOT)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("productionRules")
  void productionCodeFollowsRule(ArchRule rule) {
    rule.allowEmptyShould(true).check(production);
  }

  @Test
  void productionImportLeavesTestClassesAndFixturesOut() {
    assertThat(production.contain(OkeiApplication.class)).isTrue();
    assertThat(production.contain(ArchitectureTest.class)).isFalse();
    assertThat(production.containPackage("io.github.okeimind.devtools")).isFalse();
    // O assinante roda noutro processo; o okei-platform não tem classe no pacote dele.
    assertThat(production.containPackage("io.github.okeimind.sealing.signer")).isFalse();
    assertThat(new ClassFileImporter().importPackages("io.github.okeimind.sealing.signer"))
        .isNotEmpty();
    assertThat(production.stream().map(JavaClass::getPackageName))
        .noneMatch(name -> name.startsWith(FIXTURES));
  }

  @ParameterizedTest(name = "{0}")
  @FieldSource("MODULES")
  void modulePackageExistsAndIsNullMarked(String module) {
    String name = ROOT + "." + module;
    assertThat(production.containPackage(name)).as(name).isTrue();
    assertThat(production.getPackage(name).isAnnotatedWith(NullMarked.class)).as(name).isTrue();
  }

  // Classes-isca

  @Test
  void envelopesUsingAnAuditRepositoryBreaksTheModuleBoundary() {
    String base = FIXTURES + ".boundary.";
    assertViolations(
        modulesUseOnlyThePublicInterfaceOfOtherModules(FIXTURES + ".boundary"),
        fixtures("boundary"),
        List.of(
            base + "envelopes.AuditShortcut",
            base + "envelopes.RepositoryShortcut",
            base + "envelopes.EntityShortcut",
            base + "envelopes.AdapterShortcut",
            base + "envelopes.AdaptersPackageShortcut",
            base + "envelopes.TenancyInternalShortcut",
            base + "envelopes.CryptoInternalShortcut",
            base + "envelopes.PagingInternalShortcut"),
        List.of(
            base + "envelopes.SignerFieldCipher",
            base + "envelopes.EnvelopeListing",
            base + "envelopes.EnvelopeService",
            base + "envelopes.EnvironmentStorageUser",
            base + "envelopes.AnchorClient",
            base + "envelopes.EnvelopeQueries",
            base + "audit.AuditLog"));
  }

  @Test
  void repositoryOrEntityOutsideInternalIsRejected() {
    String base = FIXTURES + ".boundary.";
    assertViolations(
        repositoriesAndEntitiesStayInternal(FIXTURES + ".boundary"),
        fixtures("boundary"),
        List.of(
            base + "audit.AuditRecordRepository",
            base + "audit.AuditCheckpoint",
            base + "envelopes.EnvelopeQueries"),
        List.of(
            base + "audit.internal.AuditEventRepository",
            base + "audit.internal.AuditEventEntity",
            base + "audit.AuditLog",
            base + "audit.QueueAnchorAdapter"));
  }

  @Test
  void controllerOutsideApiAndWebPackagesIsRejected() {
    String base = FIXTURES + ".controllers.";
    assertViolations(
        controllersOnlyInApiAndWebPackages(FIXTURES + ".controllers"),
        fixtures("controllers"),
        List.of(base + "envelopes.StrayRestController", base + "signing.StraySigningController"),
        List.of(
            base + "api.EnvelopeController",
            base + "signing.web.SigningPageController",
            base + "validator.web.ValidationPageController"));
  }

  @Test
  void repositoryWithoutTenantScopedIsRejected() {
    String base = FIXTURES + ".tenant.";
    assertViolations(
        repositoriesAreTenantScoped(FIXTURES + ".tenant", Set.of()),
        fixtures("tenant"),
        List.of(
            base + "audit.internal.AuditEventRepository",
            base + "files.internal.StoredObjectStore",
            base + "envelopes.internal.EnvelopeDao",
            base + "signing.internal.ConsentDao",
            base + "privacy.internal.SubjectRequestDao"),
        List.of(
            base + "envelopes.internal.EnvelopeRepository", base + "iam.internal.CredentialDao"));
  }

  @Test
  void repositoryListedWithoutTenantIsAccepted() {
    String base = FIXTURES + ".tenant.";
    assertViolations(
        repositoriesAreTenantScoped(
            FIXTURES + ".tenant", Set.of(base + "audit.internal.AuditEventRepository")),
        fixtures("tenant"),
        List.of(base + "files.internal.StoredObjectStore", base + "envelopes.internal.EnvelopeDao"),
        List.of(base + "audit.internal.AuditEventRepository"));
  }

  @Test
  void daoWithEachDataAccessTypeIsRejectedOutsideInternalAndWithoutTenantScoped() {
    String base = FIXTURES + ".dao.";
    List<String> baits =
        List.of(
            base + "envelopes.NamedTemplateDao",
            base + "signing.NamedOperationsDao",
            base + "webhooks.JdbcOperationsDao");
    List<String> compliant =
        List.of(base + "envelopes.internal.EnvelopeStore", base + "tenancy.TenantContextOpener");

    for (ArchRule rule :
        List.of(
            repositoriesAndEntitiesStayInternal(FIXTURES + ".dao"),
            repositoriesAreTenantScoped(FIXTURES + ".dao", Set.of()))) {
      assertViolations(rule, fixtures("dao"), baits, compliant);
      assertThatThrownBy(() -> rule.check(fixtures("dao")))
          .hasMessageContaining("Rule '" + rule.getDescription() + "' was violated (3 times)");
    }
  }

  @Test
  void classThatOnlyUsesADataSourceIsNotARepository() {
    JavaClasses classes = fixtures("dao");
    assertThat(isRepository(classes.get(FIXTURES + ".dao.tenancy.TenantContextOpener"))).isFalse();
    assertThat(isRepository(classes.get(FIXTURES + ".dao.envelopes.NamedTemplateDao"))).isTrue();
    assertThat(isRepository(classes.get(FIXTURES + ".dao.signing.NamedOperationsDao"))).isTrue();
    assertThat(isRepository(classes.get(FIXTURES + ".dao.webhooks.JdbcOperationsDao"))).isTrue();
  }

  @Test
  void auditAppendAndOutboxOutsideATransactionAreRejected() {
    String base = FIXTURES + ".transaction.envelopes.";
    assertViolations(
        auditAndOutboxRunInsideATransaction(FIXTURES + ".transaction"),
        fixtures("transaction"),
        List.of(
            base + "UntransactionalAuditCaller",
            base + "UntransactionalOutboxCaller",
            base + "NeverPropagationCaller",
            base + "NotSupportedClassCaller",
            base + "SelfInvokingCaller.send()",
            base + "SupportsPropagationCaller.send()",
            base + "TwoLevelSelfInvokingCaller.send()",
            base + "TwoLevelSelfInvokingCaller.prepare(java.lang.String)",
            base + "TransactionalMiddleSelfInvokingCaller.send()"),
        List.of(base + "TransactionalMethodCaller", base + "TransactionalClassCaller"));
  }

  @Test
  void outboxWriterReachingAnEndpointOrASubscriptionIsRejected() {
    String base = FIXTURES + ".outboxdeps.webhooks.internal.outbox.";
    assertViolations(
        outboxWriterDoesNotReachEndpointsOrSubscriptions(FIXTURES + ".outboxdeps"),
        fixtures("outboxdeps"),
        List.of(
            base + "DirectOutboxRows",
            base + "FilteringOutboxRows> via <" + base + "TypeFilter",
            base + "TypeFilter"),
        List.of(base + "PlainOutboxRows"));
  }

  @Test
  void outboxPayloadBuiltFromAnEntityOrASignerIsRejected() {
    String base = FIXTURES + ".outboxpayload.webhooks.";
    assertViolations(
        outboxPayloadIsBuiltOnlyFromIdsAndMaskedValues(FIXTURES + ".outboxpayload"),
        fixtures("outboxpayload"),
        List.of(
            base + "OutboxPayloadAssembler",
            base
                + "internal.outbox.SignerPayloadRows> via <"
                + base
                + "internal.outbox.SignerNames",
            base + "internal.outbox.SignerNames",
            base
                + "internal.outbox.SignerReferenceRows> via <"
                + base
                + "internal.outbox.ReferenceLookup",
            base + "internal.outbox.ReferenceLookup"),
        List.of(
            base + "internal.outbox.IdPayloadRows", base + "internal.outbox.ReferenceTextRows"));
  }

  @Test
  void outboxRepositoryReachedOutsideTheWriterIsRejected() {
    String base = FIXTURES + ".outboxrepo.";
    assertViolations(
        onlyTheOutboxWriterUsesTheOutboxRepository(FIXTURES + ".outboxrepo"),
        fixtures("outboxrepo"),
        List.of(
            base + "webhooks.OutboxShortcut",
            base + "envelopes.EnvelopeCloser> via <" + base + "webhooks.OutboxShortcut"),
        List.of(
            base + "envelopes.EnvelopeService",
            base + "webhooks.OutboxWriter",
            base + "webhooks.internal.outbox.OutboxRows"));
  }

  /**
   * Só o repositório acessa a tabela pelo nome. A lista dos gatilhos esperados também a cita, como
   * rótulo do que lê no catálogo, e por isso não pode chegar ao JDBC.
   */
  @Test
  void onlyTheOutboxRepositoryNamesTheOutboxTable() {
    String triggerList = "io.github.okeimind.ops.internal.guard.MainTriggers";
    assertThat(classesNamingTheOutboxTable(production))
        .containsExactly(
            triggerList, "io.github.okeimind.webhooks.internal.outbox.OutboxRepository");
    assertThat(production.get(triggerList).getDirectDependenciesFromSelf())
        .extracting(dependency -> dependency.getTargetClass().getPackageName())
        .isNotEmpty()
        .noneMatch(name -> name.startsWith("java.sql") || name.startsWith("javax.sql"))
        .noneMatch(name -> name.startsWith("org.springframework"));
    String base = FIXTURES + ".outboxsql.";
    assertThat(classesNamingTheOutboxTable(fixtures("outboxsql")))
        .containsExactly(
            base + "envelopes.DirectOutboxInsert",
            base + "envelopes.OutboxSqlHolder",
            base + "envelopes.TwoHopInsert",
            base + "webhooks.internal.outbox.OutboxRepository");
  }

  @Test
  void validatorDependingOnClassesOutsideTheAllowlistIsRejected() {
    String base = FIXTURES + ".validatordeps.validator.";
    assertViolations(
        validatorDependsOnlyOnAllowedClasses(FIXTURES + ".validatordeps"),
        fixtures("validatordeps"),
        List.of(
            base + "KmsSigningValidator",
            base + "KeystoreReadingValidator",
            base + "StorageReadingValidator",
            base + "WebhookNotifyingValidator",
            base + "HttpCallingValidator",
            base + "FileReadingValidator",
            base + "SignerKeysValidator",
            base + "SocketOpeningValidator",
            base + "EnvelopeLookupValidator",
            base + "TimestampingValidator",
            base + "WormReadingValidator",
            base + "WormAdapterValidator"),
        List.of(
            base + "DocumentValidator",
            base + "web.ValidationPageController",
            base + "UrlOpeningValidator",
            base + "StoredDocumentsValidator",
            base + "RemoteDocumentsValidator",
            base + "StampedDocumentsValidator",
            base + "ArchivedDocumentsValidator",
            base + "KeyHoldingValidator",
            base + "FieldReadingValidator"));
  }

  @Test
  void validatorReachingSecretsStorageOrNetworkIsRejected() {
    String base = FIXTURES + ".validatordeps.validator.";
    assertViolations(
        validatorDoesNotReachSecretsStorageOrNetwork(FIXTURES + ".validatordeps"),
        fixtures("validatordeps"),
        List.of(
            base + "KmsSigningValidator",
            base + "KeystoreReadingValidator",
            base + "StorageReadingValidator",
            base + "WebhookNotifyingValidator",
            base + "HttpCallingValidator",
            base + "FileReadingValidator",
            base + "SignerKeysValidator",
            base + "SocketOpeningValidator",
            base + "UrlOpeningValidator",
            base
                + "StoredDocumentsValidator> via <"
                + FIXTURES
                + ".validatordeps.shared.StoredDocuments",
            base
                + "RemoteDocumentsValidator> via <"
                + FIXTURES
                + ".validatordeps.shared.RemoteDocuments",
            base + "TimestampingValidator",
            base + "WormReadingValidator",
            base + "WormAdapterValidator",
            base
                + "KeyHoldingValidator> via <"
                + FIXTURES
                + ".validatordeps.shared.SignerKeyLookup",
            base
                + "ArchivedDocumentsValidator> via <"
                + FIXTURES
                + ".validatordeps.shared.ArchivedDocuments",
            base
                + "StampedDocumentsValidator> via <"
                + FIXTURES
                + ".validatordeps.shared.StampedDocuments",
            base + "FieldReadingValidator> via <" + FIXTURES + ".validatordeps.shared.FieldReader",
            base
                + "AnchorStatusValidator> via <"
                + FIXTURES
                + ".validatordeps.shared.AnchorStatus"),
        List.of(
            base + "DocumentValidator",
            base + "web.ValidationPageController",
            base + "EnvelopeLookupValidator"));
  }

  @Test
  void auditVerifierReachingTheStampTheWormOrTheNetworkInTwoHopsIsRejected() {
    String base = FIXTURES + ".verifiernet.audit.";
    assertViolations(
        auditVerifierDoesNotReachStampWormOrNetwork(FIXTURES + ".verifiernet"),
        fixtures("verifiernet"),
        List.of(
            base + "verify.StampCheckingVerifier> via <" + base + "internal.StampLookup",
            base + "verify.WormComparingVerifier> via <" + base + "internal.WormLookup",
            base + "verify.RemoteVerifier> via <" + base + "internal.RemoteLookup"),
        List.of(base + "verify.OfflineVerifier"));
  }

  @Test
  void triggerGuardUsingARepositoryOrTheQueueIsRejected() {
    String base = FIXTURES + ".triggerguard.ops.internal.guard.";
    assertViolations(
        triggerGuardUsesNothingThatReadsTables(FIXTURES + ".triggerguard"),
        fixtures("triggerguard"),
        List.of(base + "ConclusionReadingGuard", base + "QueueReadingGuard"),
        List.of(base + "CatalogGuard"));
  }

  @Test
  void readingTheListOfTriggersOutsideTheGuardIsRejected() {
    String base = FIXTURES + ".triggerguard.ops.internal.";
    assertViolations(
        onlyTheTriggerGuardUsesTheListOfTriggers(FIXTURES + ".triggerguard"),
        fixtures("triggerguard"),
        List.of(base + "jobs.TriggerListReader", base + "jobs.TriggerRowsReader"),
        List.of(base + "guard.CatalogGuard"));
  }

  @Test
  void readingTheTimeWithoutTheInjectedClockIsRejected() {
    String base = FIXTURES + ".clock.";
    assertViolations(
        timeComesOnlyFromTheInjectedClock(FIXTURES + ".clock"),
        fixtures("clock"),
        List.of(
            base + "envelopes.InstantNowCaller",
            base + "envelopes.ZoneNowCaller",
            base + "envelopes.NowReference",
            base + "envelopes.CurrentTimeMillisCaller",
            base + "envelopes.NewDateCaller",
            base + "envelopes.SystemClockCaller"),
        List.of(base + "envelopes.ClockInjectedService", base + "shared.ServerClock"));
  }

  @Test
  void readingTheTimeThroughCalendarIsRejected() {
    String base = FIXTURES + ".clock.envelopes.";
    assertViolations(
        timeComesOnlyFromTheInjectedClock(FIXTURES + ".clock"),
        fixtures("clock"),
        List.of(
            base + "CalendarInstanceCaller",
            base + "CalendarInstanceInZoneCaller",
            base + "CalendarInstanceInLocaleCaller",
            base + "CalendarInstanceInZoneAndLocaleCaller",
            base + "CalendarInstanceReference",
            base + "GregorianCalendarInstanceCaller",
            base + "GregorianCalendarCaller",
            base + "GregorianCalendarInZoneCaller",
            base + "GregorianCalendarInLocaleCaller",
            base + "GregorianCalendarInZoneAndLocaleCaller",
            base + "GregorianCalendarReference"),
        List.of(base + "ExplicitDateCalendar", base + "ClockInjectedService"));
  }

  @Test
  void readingTheDateThroughAChronologyIsRejected() {
    String base = FIXTURES + ".clock.envelopes.";
    ArchRule rule = timeComesOnlyFromTheInjectedClock(FIXTURES + ".clock");
    List<String> baits =
        List.of(
            base + "IsoDateNowCaller",
            base + "IsoDateNowInZoneCaller",
            base + "ChronologyDateNowCaller",
            base + "ChronologyDateNowInZoneCaller",
            base + "HijrahDateNowCaller",
            base + "JapaneseDateNowCaller",
            base + "MinguoDateNowCaller",
            base + "ThaiBuddhistDateNowCaller",
            base + "DateNowReference");

    assertViolations(
        rule,
        fixtures("clock"),
        baits,
        List.of(base + "ChronologyClockInjectedService", base + "ClockInjectedService"));
    assertThatThrownBy(() -> rule.check(fixtures("clock")))
        .hasMessageContaining("read the current time only from the injected Clock")
        .satisfies(error -> {
          for (String bait : baits) {
            assertThat(error.getMessage().lines())
                .as(bait)
                .anyMatch(line -> line.contains(bait + ".") && line.contains(".dateNow("));
          }
        });
  }

  @Test
  void cursorThatSurvivesTheCommitIsRejected() {
    String base = FIXTURES + ".holdability.envelopes.";
    assertViolations(
        dataAccessOpensNoCursorThatSurvivesTheCommit(FIXTURES + ".holdability"),
        fixtures("holdability"),
        List.of(
            base + "HoldabilitySetter",
            base + "HoldableStatementCreator",
            base + "HoldablePreparedStatement",
            base + "HoldableCall"),
        List.of(base + "PlainStatements"));
  }

  @Test
  void tenantRepositoryOpeningATransactionInCodeIsRejected() {
    String base = FIXTURES + ".tenanttx.";
    assertViolations(
        tenantRepositoriesDoNotOpenTransactionsInCode(FIXTURES + ".tenanttx"),
        fixtures("tenanttx"),
        List.of(
            base + "envelopes.internal.TemplateEnvelopeRepository",
            base + "envelopes.internal.ManagerEnvelopeRepository",
            base
                + "envelopes.internal.NestedTransactionEnvelopeRepository> via <"
                + base
                + "envelopes.internal.NestedTransactionEnvelopeRepository$Transactions",
            base
                + "envelopes.internal.HelperTransactionEnvelopeRepository> via <"
                + base
                + "envelopes.internal.EnvelopeTransactions"),
        List.of(
            base + "envelopes.internal.PlainEnvelopeRepository",
            base + "envelopes.EnvelopeService",
            base + "tenancy.internal.ScopedTransactions"));
  }

  @Test
  void keystoreAccessedOutsidePrivacyIsRejected() {
    String base = FIXTURES + ".keystoreaccess.";
    assertViolations(
        onlyPrivacyAccessesTheKeystore(FIXTURES + ".keystoreaccess"),
        fixtures("keystoreaccess"),
        List.of(base + "envelopes.KeystoreShortcut", base + "audit.keystore.AuditKeystoreReader"),
        List.of(base + "envelopes.EnvelopeKeys", base + "privacy.KeyService"));
  }

  @Test
  void wormPortJcsOrWormAdapterOutsideSharedIsRejected() {
    String base = FIXTURES + ".placement.";
    assertViolations(
        wormPortAndJcsLiveInShared(FIXTURES + ".placement"),
        fixtures("placement"),
        List.of(
            base + "audit.WormPort",
            base + "audit.adapters.worm.AuditWorm",
            base + "envelopes.Jcs"),
        List.of(
            base + "shared.WormPort",
            base + "shared.Jcs",
            base + "shared.adapters.worm.DirectoryWorm"));
  }

  @Test
  void iamDrawingRandomValuesOutsideSecureRandomIsRejected() {
    String base = FIXTURES + ".iamrandom.";
    assertViolations(
        iamDrawsRandomValuesOnlyFromSecureRandom(FIXTURES + ".iamrandom"),
        fixtures("iamrandom"),
        List.of(
            base + "iam.internal.RandomKeyIds",
            base + "iam.internal.MathRandomKeyIds",
            base + "iam.internal.ThreadLocalKeyIds",
            base + "iam.internal.SplittableKeyIds",
            base + "iam.internal.DefaultGeneratorKeyIds",
            base + "iam.internal.UuidV7KeyIds"),
        List.of(base + "iam.internal.SecureKeyIds", base + "envelopes.EnvelopeSampler"));
  }

  @Test
  void routesOfProductionComeOnlyFromControllers() {
    routesComeOnlyFromControllers(ROOT).check(production);
  }

  @Test
  void routeOutsideTheControllersIsRejected() {
    String base = FIXTURES + ".functionalroute.";
    String function = "org.springframework.web.servlet.function.";
    assertThat(
            routesComeOnlyFromControllers(FIXTURES + ".functionalroute")
                .evaluate(fixtures("functionalroute"))
                .getFailureReport()
                .getDetails())
        .containsExactlyInAnyOrder(
            base + "FunctionalRoutes.functionalRoute() returns " + function + "RouterFunction",
            base + "OtherFunctionalRoutes.pageRoute() returns " + function + "RouterFunction",
            base + "OwnRouterFunction implements " + function + "RouterFunction",
            base + "OwnHandlerFunction implements " + function + "HandlerFunction",
            base + "OwnHttpRequestHandler implements org.springframework.web.HttpRequestHandler",
            base + "OwnServletController implements org.springframework.web.servlet.mvc.Controller",
            base
                + "LambdaHandler.lambdaHandler() returns"
                + " org.springframework.web.HttpRequestHandler");
  }

  @Test
  void iamDependingOnTheWebOrSpringSecurityIsRejected() {
    String base = FIXTURES + ".iamweb.";
    assertViolations(
        iamDependsOnNeitherTheWebNorSpringSecurity(FIXTURES + ".iamweb"),
        fixtures("iamweb"),
        List.of(
            base + "iam.internal.ServletKeyReader",
            base + "iam.internal.ResponseKeyWriter",
            base + "iam.internal.SecurityKeyAuthentication",
            base + "iam.internal.ApiShortcut",
            base + "iam.internal.DevtoolsShortcut"),
        List.of(base + "iam.KeyFormat", base + "api.KeyController"));
  }

  @Test
  void productionKeyGeneratorIsCheckedByTheIamRules() {
    assertThat(production.contain("io.github.okeimind.iam.internal.SecureApiKeyGenerator"))
        .isTrue();
  }

  @Test
  void comparingTheSecretOutsideTheComparatorIsRejected() {
    String base = FIXTURES + ".secretcompare.";
    assertViolations(
        iamComparesTheSecretOnlyInTheComparator(FIXTURES + ".secretcompare"),
        fixtures("secretcompare"),
        List.of(
            base + "iam.internal.ArraysEqualsCheck",
            base + "iam.internal.ArraysCompareCheck",
            base + "iam.internal.ArraysMismatchCheck",
            base + "iam.internal.BufferCheck",
            base + "iam.internal.SecondDigestCheck",
            base + "iam.internal.TextSecretParser"),
        List.of(
            base + "iam.internal.SecretComparator",
            base + "iam.internal.QuietParser",
            base + "envelopes.ChecksumMatcher"));
  }

  /** O controller de teste da API, com rotas reais em {@code /v1}, cumpre a regra do escopo. */
  @Test
  void apiTestControllerDeclaresTheScopeOnEveryV1Method() {
    JavaClasses apiTests = new ClassFileImporter().importPackages(ROOT + ".api.security");
    assertThat(apiTests.contain(ROOT + ".api.security.ApiTestController")).isTrue();

    apiControllerMethodsDeclareTheApiScope(ROOT).check(apiTests);
  }

  @Test
  void productionComparatorIsTheOneTheRuleExempts() {
    assertThat(production.contain(ROOT + "." + SECRET_COMPARATOR)).isTrue();
  }

  @Test
  void v1HandlerWithoutTheApiScopeIsRejected() {
    String base = FIXTURES + ".scopes.api.";
    ArchRule rule = apiControllerMethodsDeclareTheApiScope(FIXTURES + ".scopes");
    assertThatThrownBy(() -> rule.check(fixtures("scopes")))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains(
                  base + "EnvelopeController.create(",
                  base + "EnvelopeController.remove(",
                  base + "EnvelopeController.rename(",
                  base + "UsageController.usage(")
              .doesNotContain(base + "EnvelopeController.list(")
              .doesNotContain(base + "EnvelopeController.helper(")
              .doesNotContain(base + "StatusController.status(")
              .contains("was violated (4 times)");
        });
  }

  @Test
  void stateMachineReachingSpringJdbcOrTenancyIsRejected() {
    String base = FIXTURES + ".statepurity.envelopes.";
    assertViolations(
        stateMachinesArePure(FIXTURES + ".statepurity"),
        fixtures("statepurity"),
        List.of(
            base + "state.SpringMachine",
            base + "state.JdbcMachine",
            base + "state.ContextMachine",
            base + "state.TwoHopContextMachine> via <" + base + "internal.ContextBridge",
            base + "state.TwoHopJdbcMachine> via <" + base + "internal.ConnectionBridge"),
        List.of(base + "state.PureMachine"));
  }

  @Test
  void opsToolDeclaringAnActorOrAppendingOutsideTheOperatorIdentityIsRejected() {
    String base = FIXTURES + ".opstool.";
    assertViolations(
        opsToolDeclaresNoActorAndAppendsOnlyThroughTheOperatorIdentity(FIXTURES + ".opstool"),
        fixtures("opstool"),
        List.of(
            base
                + "ops.cli.DirectPlatform> <"
                + base
                + "ops.cli.DirectPlatform.run(java.lang.String)>: ",
            base + "ops.cli.PlatformByEnum>",
            base + "ops.cli.TwoHopPlatform> <",
            base + "privacy.Purger.purge(java.lang.String)>: ",
            base + "ops.cli.InjectedPlatform> <",
            base + "privacy.internal.PlatformCleaner.clean(java.lang.String)>: ",
            base + "ops.cli.AppendWithoutIdentity>",
            base + "ops.cli.TwoHopAppend> <",
            base + "envelopes.CancelService.cancel(java.lang.String)>: ",
            base + "ops.cli.InjectedAppend> <",
            base + "envelopes.internal.TrailArchive.archive(java.lang.String)>: ",
            base + "envelopes.BatchMain>"),
        List.of(
            base + "ops.cli.IdentifiedCancel",
            base + "ops.cli.Dispatcher",
            base + "ops.cli.ToolMain",
            base + "iam.operator.OperatorIdentity"));
  }

  @Test
  void dependingOnTheOpsToolIsRejectedAlsoInTwoHops() {
    String base = FIXTURES + ".opstool.";
    assertViolations(
        nothingDependsOnTheOpsTool(FIXTURES + ".opstool"),
        fixtures("opstool"),
        List.of(
            base + "envelopes.internal.ToolBridge>",
            base + "webhooks.UsesTheTool> via <" + base + "envelopes.internal.ToolBridge>"),
        List.of(base + "envelopes.CancelService", base + "privacy.Purger"));
  }

  @Test
  void opsToolUsingTheInternalOfAnotherModuleIsRejected() {
    String base = FIXTURES + ".opstool.";
    assertViolations(
        opsToolUsesNoInternalOfAnotherModule(FIXTURES + ".opstool"),
        fixtures("opstool"),
        List.of(base + "ops.cli.InternalShortcut."),
        List.of(base + "ops.cli.IdentifiedCancel", base + "ops.cli.Dispatcher"));
  }

  @Test
  void mainOutsideTheFixedListIsRejected() {
    String base = FIXTURES + ".opstool.";
    assertViolations(
        onlyTheListedClassesHaveAMain(FIXTURES + ".opstool", Set.of(base + "ops.cli.ToolMain")),
        fixtures("opstool"),
        List.of(base + "envelopes.BatchMain has a main outside the fixed list"),
        List.of(base + "ops.cli.ToolMain"));
  }

  /** As regras 18 a 21 valem para as classes reais: os dois main e o mecanismo de identidade. */
  @Test
  void productionMainsAndOperatorIdentityAreTheOnesTheOpsRulesName() {
    assertThat(
            production.stream()
                .filter(ArchitectureTest::hasMain)
                .map(JavaClass::getName)
                .collect(java.util.stream.Collectors.toSet()))
        .isEqualTo(MAIN_CLASSES);
    assertThat(production.contain(ROOT + ".iam.operator.OperatorIdentity")).isTrue();
    assertThat(production.contain(ROOT + ".audit.ActorContext")).isTrue();
    assertThat(production.contain(ROOT + ".audit.AuditTrail")).isTrue();
    assertThat(production.containPackage(ROOT + ".ops.cli")).isTrue();
  }

  @Test
  void scopeSwitchOutsideTheOpsToolIsRejectedDirectlyInTwoHopsInALambdaAndThroughAnInterface() {
    String base = FIXTURES + ".scopeswitch.";
    assertViolations(
        onlyTheOpsToolSwitchesTheTenantScope(FIXTURES + ".scopeswitch"),
        fixtures("scopeswitch"),
        List.of(
            base + "envelopes.DirectSwitch>",
            base + "envelopes.internal.SwitchHelper>",
            base + "envelopes.TwoHopSwitch> via <" + base + "envelopes.internal.SwitchHelper>",
            base + "webhooks.LambdaSwitch>",
            base + "sealing.internal.SwitchingScopeHelper>",
            base
                + "sealing.InjectedSwitch> via <"
                + base
                + "sealing.ScopeHelper> via <"
                + base
                + "sealing.internal.SwitchingScopeHelper>"),
        List.of(base + "envelopes.SingleScope", base + "ops.cli.StatusCommand"));
  }

  /** A regra 17 vale para o método real do contexto de tenant. */
  @Test
  void productionScopeSwitchIsTheMethodTheRuleNames() throws NoSuchMethodException {
    assertThat(
            io.github.okeimind.tenancy.TenantContext.class.getMethod(
                "switchScope",
                io.github.okeimind.tenancy.TenantScope.class,
                java.util.function.Supplier.class))
        .isNotNull();
  }

  @Test
  void storagePortReachedOutsideTheEnvironmentComponentIsRejected() {
    String base = FIXTURES + ".storageaccess.";
    assertViolations(
        storagePortOnlyThroughTheEnvironmentComponent(FIXTURES + ".storageaccess"),
        fixtures("storageaccess"),
        List.of(
            base + "envelopes.DirectUpload>",
            base + "envelopes.internal.UploadBridge>",
            base + "envelopes.ArchiveJob> via <" + base + "envelopes.internal.UploadBridge>",
            base + "sealing.AdapterShortcut>",
            base + "sealing.LazyStorage>"),
        // O BucketAdapter aparece na mensagem como alvo da isca AdapterShortcut, e não como origem.
        List.of(
            base + "envelopes.DocumentArchive",
            base + "tenancy.environment.EnvironmentStorageAccess",
            base + "files.adapters.s3.BucketConfiguration",
            base + "files.ObjectKeys"));
  }

  /** A regra 15 vale para o componente real e para a porta real. */
  @Test
  void productionStorageComponentAndPortAreTheOnesTheStorageRuleNames() {
    assertThat(production.contain(ROOT + ".tenancy.environment.EnvironmentStorageAccess")).isTrue();
    assertThat(production.contain(ROOT + ".files.StoragePort")).isTrue();
    assertThat(production.get(ROOT + ".files.StoragePort").isInterface()).isTrue();
  }

  @Test
  void productionStateMachinesAreCheckedByThePurityRule() {
    assertThat(production.containPackage(ROOT + ".envelopes.state")).isTrue();
    assertThat(
            production.stream()
                .filter(type -> type.getPackageName().equals(ROOT + ".envelopes.state"))
                .map(JavaClass::getSimpleName))
        .contains("StateMachine", "StateMachines", "EnvelopeStatus");
  }

  /**
   * Aplica a regra às classes-isca e espera a falha. A mensagem precisa citar cada isca e nenhuma
   * das classes que cumprem a regra.
   */
  private static void assertViolations(
      ArchRule rule, JavaClasses classes, List<String> baits, List<String> compliant) {
    assertThatThrownBy(() -> rule.check(classes))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message).contains(baits);
          for (String name : compliant) {
            assertThat(message).doesNotContain(name + ".").doesNotContain(name + ">");
          }
        });
  }

  @Test
  void signerKeyTombstoneRepositoryIsAnExceptionOfRuleThreeWithItsReason() {
    assertThat(NON_TENANT_REPOSITORIES)
        .containsKey("io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository");
    assertThat(
            NON_TENANT_REPOSITORIES.get(
                "io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository"))
        .contains("signer_key_tombstone")
        .contains("sem tenant");
    assertThat(
            production.contain(
                "io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository"))
        .isTrue();
  }

  @Test
  void controlRunsIsAnExceptionOfRuleThreeWithItsReason() {
    String name = "io.github.okeimind.shared.ControlRuns";
    assertThat(NON_TENANT_REPOSITORIES.get(name)).contains("control_run").contains("sem tenant");
    assertThat(production.contain(name)).isTrue();
  }

  @Test
  void rewriteStateRepositoryIsAnExceptionOfRuleThreeWithItsReason() {
    String name = "io.github.okeimind.privacy.internal.keys.SignerKeyRewriteRepository";
    assertThat(NON_TENANT_REPOSITORIES).containsKey(name);
    assertThat(NON_TENANT_REPOSITORIES.get(name))
        .contains("signer_key_rewrite")
        .contains("maintenance_run")
        .contains("sem tenant");
    assertThat(production.contain(name)).isTrue();
    assertThat(isRepository(production.get(name))).isTrue();
  }

  /**
   * A verificação de partições e o job da reescrita não criam dependência nova: as classes ficam no
   * pacote interno da {@code privacy} e não alcançam a {@code audit} (regra que a varredura acima
   * já aplica a todo o código de produção).
   */
  @Test
  void partitionCheckAndRewriteStayInsidePrivacyWithoutReachingAudit() {
    for (String name :
        List.of(
            "io.github.okeimind.privacy.internal.keys.KeystorePartitionVerifier",
            "io.github.okeimind.privacy.internal.keys.KeystoreRewrite",
            "io.github.okeimind.privacy.internal.keys.KeystoreWalCycle",
            "io.github.okeimind.privacy.internal.keys.SignerKeyPartition",
            "io.github.okeimind.privacy.internal.keys.SignerKeyRewriteRepository")) {
      assertThat(production.contain(name)).as(name).isTrue();
      assertThat(production.get(name).getDirectDependenciesFromSelf())
          .as(name)
          .noneMatch(dependency ->
              dependency.getTargetClass().getPackageName().startsWith(ROOT + ".audit")
                  || dependency.getTargetClass().getPackageName().startsWith(ROOT + ".ops"));
    }
  }

  @Test
  void keyMaterialOrCryptoServiceBuiltOutsidePrivacyIsRejected() {
    String base = FIXTURES + ".keymaterial.";
    assertViolations(
        keyMaterialStaysInPrivacy(FIXTURES + ".keymaterial"),
        fixtures("keymaterial"),
        List.of(
            base + "envelopes.SubkeysReader",
            base + "envelopes.SubkeysHolder",
            base + "envelopes.DataKeyUser",
            base + "envelopes.KeyCacheReader",
            base + "envelopes.OwnFieldCrypto",
            base + "envelopes.OwnTrailHmac",
            base + "envelopes.OwnImageCrypto"),
        List.of(base + "envelopes.SignerFieldWriter", base + "privacy.CryptoWiring"));
  }

  @Test
  void cryptoIsAPublicSubpackageOfPrivacyAndNothingBelowIt() {
    assertThat(PUBLIC_SUBPACKAGES).contains("privacy.crypto");
    assertThat(production.contain(ROOT + ".privacy.crypto.FieldCrypto")).isTrue();
    assertThat(production.contain(ROOT + ".privacy.crypto.SubkeyLease")).isTrue();
    assertThat(production.get(ROOT + ".privacy.crypto.SubkeyLease").getModifiers())
        .doesNotContain(com.tngtech.archunit.core.domain.JavaModifier.PUBLIC);
    for (String internal : List.of("Aad", "CiphertextV1", "Purpose", "StrictUtf8")) {
      assertThat(production.get(ROOT + ".privacy.crypto." + internal).getModifiers())
          .as(internal)
          .doesNotContain(com.tngtech.archunit.core.domain.JavaModifier.PUBLIC);
    }
  }

  @Test
  void privacyDependingOnAuditIsRejected() {
    String base = FIXTURES + ".privacyaudit.";
    assertViolations(
        privacyDoesNotDependOnAudit(FIXTURES + ".privacyaudit"),
        fixtures("privacyaudit"),
        List.of(base + "privacy.DestructionEvents"),
        List.of(base + "audit.DestructionEventHook"));
  }

  @Test
  void auditCatalogRulePointsToAnotherImplementation() {
    String base = FIXTURES + ".catalogswap.";
    assertViolations(
        auditCatalogHasOnlyTheStandardImplementation(FIXTURES + ".catalogswap"),
        fixtures("catalogswap"),
        List.of(base + "audit.internal.PermissiveCatalog"),
        List.of(base + "audit.internal.StandardEventCatalog"));
  }
}
