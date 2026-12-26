package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialRecheck;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.aop.Advisor;
import org.springframework.aop.PointcutAdvisor;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Toda rota que não é de leitura e exige um escopo que administra acesso lê a credencial de novo
 * antes de gravar. A regra percorre as rotas que a aplicação registrou no papel {@code api}, com o
 * escopo do método, que o {@code OpenApiConformanceTest} compara com o {@code x-scopes} do
 * contrato. As iscas mostram que ela pega a rota que escapa, e os casos por HTTP, o que a nova
 * leitura faz em cada tipo de rota.
 */
@SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@ApiRole
class WriteRevalidationRuleTest {

  /** Lista fixa do teste, e não a do código. */
  private static final Set<String> ACCESS_SCOPES =
      Set.of("credentials:manage", "accounts:manage", "webhooks:manage");

  private static final Set<RequestMethod> READS =
      Set.of(RequestMethod.GET, RequestMethod.HEAD, RequestMethod.OPTIONS);

  private static final Pattern SCOPE = Pattern.compile("hasAuthority\\('SCOPE_([a-z:]+)'\\)");

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping mapping;

  /** As rotas da classe: as que gravam e exigem um dos escopos. */
  static List<HandlerMethod> accessChanges(RequestMappingHandlerMapping mapping) {
    List<HandlerMethod> found = new ArrayList<>();
    for (Map.Entry<RequestMappingInfo, HandlerMethod> route :
        mapping.getHandlerMethods().entrySet()) {
      Set<RequestMethod> methods = route.getKey().getMethodsCondition().getMethods();
      boolean writes = methods.isEmpty() || !READS.containsAll(methods);
      if (writes && ACCESS_SCOPES.contains(scope(route.getValue()))) {
        found.add(route.getValue());
      }
    }
    return found;
  }

  /** As rotas da classe que chegam ao método sem a nova leitura. */
  static List<String> violations(RequestMappingHandlerMapping mapping) {
    return accessChanges(mapping).stream()
        .filter(route -> !revalidates(route))
        .map(route -> route.getBeanType().getSimpleName() + "." + route.getMethod().getName())
        .sorted()
        .toList();
  }

  private static String scope(HandlerMethod route) {
    PreAuthorize rule =
        AnnotatedElementUtils.findMergedAnnotation(route.getMethod(), PreAuthorize.class);
    if (rule == null) {
      rule = AnnotatedElementUtils.findMergedAnnotation(route.getBeanType(), PreAuthorize.class);
    }
    if (rule == null) {
      return "";
    }
    Matcher matcher = SCOPE.matcher(rule.value().strip());
    return matcher.matches() ? matcher.group(1) : "";
  }

  private static boolean revalidates(HandlerMethod route) {
    if (!(route.createWithResolvedBean().getBean() instanceof Advised proxy)) {
      return false;
    }
    for (Advisor advisor : proxy.getAdvisors()) {
      if (advisor.getAdvice() instanceof AccessChangeInterceptor
          && advisor instanceof PointcutAdvisor chosen
          && chosen
              .getPointcut()
              .getMethodMatcher()
              .matches(route.getMethod(), route.getBeanType())) {
        return true;
      }
    }
    return false;
  }

  @Test
  void everyProductionRouteThatChangesAccessReadsTheCredentialAgain() {
    assertThat(violations(mapping)).isEmpty();
  }

  /** Com a mesma ordem, quem vem antes dependeria do registro dos beans. */
  @Test
  void theOrderOfTheNewReadIsStrictlyBeforeTheIdempotency(
      @Autowired @Qualifier("accessChangeAdvisor") Advisor newRead,
      @Autowired @Qualifier("idempotencyAdvisor") Advisor idempotency) {
    assertThat(((Ordered) newRead).getOrder()).isLessThan(((Ordered) idempotency).getOrder());
  }

  /** Rotas de teste com cada escopo, um autenticador e uma nova leitura controlados pelo teste. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
  @ApiRole
  @Import({WriteRevalidationTestController.class, Fakes.class})
  class Routes {

    private final HttpClient client = HttpClient.newHttpClient();

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mapping;

    @Autowired private Fakes fakes;
    @LocalServerPort private int port;

    @BeforeEach
    void reset() {
      WriteRevalidationTestController.CALLS.set(0);
      fakes.refusal = null;
      fakes.reads.clear();
    }

    private HttpResponse<String> send(
        String method, String route, String authorization, String... headers) throws Exception {
      HttpRequest.Builder request =
          HttpRequest.newBuilder(
                  URI.create(
                      "http://localhost:"
                          + port
                          + WriteRevalidationTestController.PATH
                          + "/"
                          + route))
              .header(HttpHeaders.AUTHORIZATION, authorization)
              .method(method, BodyPublishers.noBody());
      if (headers.length > 0) {
        request.headers(headers);
      }
      return client.send(request.build(), BodyHandlers.ofString());
    }

    // A regra

    @Test
    void theRuleSeesTheFourWritesOfTheClassAndAcceptsThem() {
      assertThat(accessChanges(mapping))
          .extracting(route -> route.getMethod().getName())
          .contains("credentials", "accounts", "changeWebhook", "removeWebhook")
          .doesNotContain("read", "envelopes");
      assertThat(violations(mapping)).isEmpty();
    }

    /** Um objeto registrado à mão não passa pelo proxy, e a rota gravaria sem a nova leitura. */
    @Test
    void aRouteOutsideTheProxyFails() throws Exception {
      RequestMappingInfo route =
          RequestMappingInfo.paths(WriteRevalidationTestController.PATH + "/raw")
              .methods(RequestMethod.POST)
              .options(mapping.getBuilderConfiguration())
              .build();
      mapping.registerMapping(
          route,
          new WriteRevalidationTestController(),
          WriteRevalidationTestController.class.getDeclaredMethod("credentials"));
      try {
        assertThat(violations(mapping))
            .containsExactly("WriteRevalidationTestController.credentials");
      } finally {
        mapping.unregisterMapping(route);
      }
    }

    // O que a nova leitura faz

    @ParameterizedTest
    @CsvSource({"POST,credentials", "PUT,accounts", "PATCH,webhooks", "DELETE,webhooks"})
    void aWriteReadsTheCredentialOnceInTheTransactionOfTheActor(String method, String route)
        throws Exception {
      assertThat(send(method, route, Fakes.MANAGER).statusCode()).isEqualTo(200);

      assertThat(fakes.reads).containsExactly(fakes.manager.scope());
      assertThat(WriteRevalidationTestController.CALLS).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({"POST,credentials", "PUT,accounts", "PATCH,webhooks", "DELETE,webhooks"})
    void aCredentialThatIsNoLongerValidGetsTheSame401OfAnInvalidOne(String method, String route)
        throws Exception {
      HttpResponse<String> invalid = send(method, route, "Bearer unknown");
      fakes.refusal = Refusal.UNAUTHENTICATED;

      HttpResponse<String> refused = send(method, route, Fakes.MANAGER);

      assertThat(refused.statusCode()).isEqualTo(401);
      assertThat(WriteRevalidationTestController.CALLS).hasValue(0);
      assertThat(names(refused))
          .isEqualTo(names(invalid))
          .noneMatch(name -> name.startsWith("x-ratelimit"));
      assertThat(refused.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).contains("Bearer");
      assertThat(withoutRequestId(refused.body())).isEqualTo(withoutRequestId(invalid.body()));
    }

    @Test
    void aDeactivatedOrganizationOrAccountGets403() throws Exception {
      fakes.refusal = Refusal.FORBIDDEN;

      HttpResponse<String> refused = send("POST", "credentials", Fakes.MANAGER);

      assertThat(refused.statusCode()).isEqualTo(403);
      assertThat(refused.body()).contains("\"forbidden\"");
      assertThat(refused.headers().firstValue(RateLimitHeaders.LIMIT)).isPresent();
      assertThat(WriteRevalidationTestController.CALLS).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({"GET,credentials", "HEAD,credentials", "POST,envelopes"})
    void aReadAndABusinessWriteStayWithTheCache(String method, String route) throws Exception {
      fakes.refusal = Refusal.UNAUTHENTICATED;

      assertThat(send(method, route, Fakes.MANAGER).statusCode()).isEqualTo(200);

      assertThat(fakes.reads).isEmpty();
    }

    @Test
    void withoutTheScopeTheAnswerIs403BeforeTheDatabase() throws Exception {
      fakes.refusal = Refusal.UNAUTHENTICATED;

      assertThat(send("POST", "credentials", Fakes.READER).statusCode()).isEqualTo(403);

      assertThat(fakes.reads).isEmpty();
    }

    /** Sem banco, a idempotência falharia com 500: o 401 mostra que a nova leitura vem antes. */
    @Test
    void theCredentialIsReadAgainBeforeTheIdempotency() throws Exception {
      fakes.refusal = Refusal.UNAUTHENTICATED;

      HttpResponse<String> refused =
          send(
              "POST",
              "credentials",
              Fakes.MANAGER,
              "Idempotency-Key",
              UUID.randomUUID().toString());

      assertThat(refused.statusCode()).isEqualTo(401);
    }

    /** Os cabeçalhos, menos o que só diz como o corpo foi enviado. */
    private static Set<String> names(HttpResponse<String> response) {
      return response.headers().map().keySet().stream()
          .map(name -> name.toLowerCase(Locale.ROOT))
          .filter(name -> !name.equals("content-length") && !name.equals("transfer-encoding"))
          .collect(Collectors.toSet());
    }

    private static String withoutRequestId(String body) {
      return body.replaceAll("\"request_id\":\"[^\"]+\"", "");
    }
  }

  /** Credenciais, transação e nova leitura de teste, sem banco. */
  @TestConfiguration(proxyBeanMethods = false)
  static class Fakes {

    static final String MANAGER = "Bearer " + random();
    static final String READER = "Bearer " + random();

    final RequestActor manager =
        actor(
            Set.of("credentials:manage", "accounts:manage", "webhooks:manage", "envelopes:write"));
    final RequestActor reader = actor(Set.of("envelopes:read"));

    volatile @Nullable Refusal refusal;

    /** Escopo aberto em cada nova leitura; nulo fora da transação. */
    final List<@Nullable TenantScope> reads = new ArrayList<>();

    private @Nullable TenantScope open;

    @Bean
    ApiKeyAuthenticator revalidationAuthenticator() {
      return (values, target) ->
          values.equals(List.of(MANAGER))
              ? new AuthenticationResult.Authenticated(manager)
              : values.equals(List.of(READER))
                  ? new AuthenticationResult.Authenticated(reader)
                  : Refusal.UNAUTHENTICATED;
    }

    /** Escreve os cabeçalhos de limite, como a autenticação faz, antes de responder. */
    @Bean
    CredentialRecheck revalidationRecheck() {
      return actor -> {
        reads.add(TransactionSynchronizationManager.isActualTransactionActive() ? open : null);
        HttpServletResponse response =
            Objects.requireNonNull(
                ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes())
                    .getResponse());
        for (String header :
            List.of(RateLimitHeaders.LIMIT, RateLimitHeaders.REMAINING, RateLimitHeaders.RESET)) {
          response.setHeader(header, "1");
        }
        return Optional.ofNullable(refusal);
      };
    }

    @Bean
    TenantContext revalidationTenants() {
      return new TenantContext() {
        @Override
        public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
          open = scope;
          TransactionSynchronizationManager.setActualTransactionActive(true);
          try {
            return work.doInTransaction(new SimpleTransactionStatus());
          } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            open = null;
          }
        }

        @Override
        public <T extends @Nullable Object> T call(
            TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
          return call(scope, work);
        }

        @Override
        public TenantScope currentScope() {
          return Objects.requireNonNull(open);
        }

        @Override
        public <T extends @Nullable Object> T switchScope(TenantScope scope, Supplier<T> work) {
          throw new UnsupportedOperationException("the scope switch is only for the ops tool");
        }
      };
    }

    private static RequestActor actor(Set<String> scopes) {
      return TestActors.of(
          UUID.randomUUID(), TenantScope.org("production", UUID.randomUUID()), null, scopes);
    }

    private static String random() {
      byte[] bytes = new byte[24];
      new SecureRandom().nextBytes(bytes);
      return HexFormat.of().formatHex(bytes);
    }
  }
}
