package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.okeimind.api.contract.OpenApiContract;
import io.github.okeimind.api.contract.TooManyRequestsContract;
import io.github.okeimind.api.contract.TooManyRequestsContract.Origin;
import io.github.okeimind.api.ratelimit.AuthFailureLimiter;
import io.github.okeimind.api.ratelimit.CredentialRateLimiter;
import io.github.okeimind.api.ratelimit.RateLimitDecision;
import io.github.okeimind.api.ratelimit.RateLimitQuota;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult.Authenticated;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialCheckpoint;
import io.github.okeimind.iam.CredentialIdentity;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * O filtro de chave e as falhas de autenticação, com o autenticador e os limitadores simulados: os
 * baldes das falhas só são consultados depois de a autenticação falhar, trocam o 401 por um 429 com
 * {@code Retry-After} e nunca recusam a credencial correta.
 */
class ApiKeyAuthenticationFilterTest {

  private static final OpenApiContract CONTRACT = OpenApiContract.load();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
  private final CredentialRateLimiter limiter = mock(CredentialRateLimiter.class);
  private final AuthFailureLimiter failures = mock(AuthFailureLimiter.class);
  private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/things");
  private final MockHttpServletResponse response = new MockHttpServletResponse();
  private final MockFilterChain chain = new MockFilterChain();
  private ApiKeyAuthenticationFilter filter;

  @BeforeEach
  void setUp() {
    filter =
        new ApiKeyAuthenticationFilter(
            authenticator,
            limiter,
            failures,
            AccessErrorWriters.unauthorized(JSON),
            AccessErrorWriters.forbidden(JSON),
            new RequestAttributeSecurityContextRepository(),
            JSON);
  }

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void failureWithTokensLeftIsTheUsual401() throws Exception {
    authenticationFails("key-id");
    when(failures.failed(any(), any())).thenReturn(Optional.empty());

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
    assertThat(response.containsHeader("Retry-After")).isFalse();
    verify(failures).failed(request, "key-id");
  }

  @Test
  void failureWithoutTokensIsA429AfterTheAuthentication() throws Exception {
    authenticationFails("key-id");
    when(failures.failed(any(), any())).thenReturn(Optional.of(Duration.ofMillis(1_500)));

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(429);
    assertThat(response.getHeader("Retry-After")).isEqualTo("2");
    assertThat(response.getContentAsString()).contains("rate_limited").doesNotContain("key-id");
    assertThat(response.containsHeader("WWW-Authenticate")).isFalse();
    assertThat(response.getHeaderNames()).noneMatch(name -> name.startsWith("X-RateLimit"));
    assertThat(
            TooManyRequestsContract.problems(
                CONTRACT, Origin.AUTHENTICATION_FAILURES, response.getHeaderNames()))
        .isEmpty();
    assertThat(chain.getRequest()).isNull();
    InOrder order = inOrder(authenticator, failures);
    order.verify(authenticator).authenticate(any(), any(), any());
    order.verify(failures).failed(request, "key-id");
    verify(limiter, never()).consume(any());
  }

  /** Sem a consulta da credencial, não se sabe se ela vale: nem 401, nem falha contada. */
  @Test
  void databaseThatDoesNotAnswerIsA503() throws Exception {
    when(authenticator.authenticate(any(), any(), any()))
        .thenThrow(
            new CannotGetJdbcConnectionException(
                "no connection", new SQLTransientConnectionException("pool-address")));

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("1");
    assertThat(response.getContentAsString())
        .contains("service_unavailable")
        .doesNotContain("pool-address");
    assertThat(response.containsHeader("WWW-Authenticate")).isFalse();
    assertThat(chain.getRequest()).isNull();
    verify(failures, never()).failed(any(), any());
  }

  @Test
  void otherFailureOfTheAuthenticationIsNotTurnedInto503() {
    when(authenticator.authenticate(any(), any(), any()))
        .thenThrow(new IllegalStateException("bug"));

    assertThatIllegalStateException()
        .isThrownBy(() -> filter.doFilter(request, response, chain))
        .withMessage("bug");
  }

  /** O 429 da credencial traz os três cabeçalhos do limite, como o contrato declara. */
  @Test
  void credentialWithoutTokensIsA429WithEveryDeclaredHeader() throws Exception {
    CredentialIdentity identity =
        new CredentialIdentity(UUID.randomUUID(), "production", UUID.randomUUID(), null);
    when(limiter.consume(identity))
        .thenReturn(
            new RateLimitDecision.Limited(new RateLimitQuota(600, 0, 1), Duration.ofSeconds(1)));
    when(authenticator.authenticate(any(), any(), any()))
        .thenAnswer(call -> {
          assertThat(call.getArgument(2, CredentialCheckpoint.class).admit(identity)).isFalse();
          return Refusal.LIMITED;
        });

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(429);
    assertThat(
            TooManyRequestsContract.problems(
                CONTRACT, Origin.CREDENTIAL, response.getHeaderNames()))
        .isEmpty();
    verifyNoInteractions(failures);
  }

  @Test
  void failureWithoutAReadableKeyHasNoKeyId() throws Exception {
    authenticationFails(null);
    when(failures.failed(any(), any())).thenReturn(Optional.empty());

    filter.doFilter(request, response, chain);

    verify(failures).failed(eq(request), eq(null));
  }

  /** Com os baldes das falhas esgotados, a credencial correta segue sem consultá-los. */
  @Test
  void correctCredentialNeverMeetsTheFailureBuckets() throws Exception {
    authenticationSucceeds();
    when(failures.failed(any(), any())).thenReturn(Optional.of(Duration.ofSeconds(2)));

    filter.doFilter(request, response, chain);

    assertThat(chain.getRequest()).isSameAs(request);
    assertThat(response.getStatus()).isEqualTo(200);
    verifyNoInteractions(failures);
  }

  /** Repetido, o {@code account_id} é 400; vazio ou malformado, 422. Os dois, depois da chave. */
  @Test
  void repeatedAccountIdIsABadRequestAndAMalformedOneIsAValidationFailure() throws Exception {
    authenticationSucceeds();
    request.setQueryString("account_id=a&account_id=a");
    request.addParameter("account_id", "a", "a");

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(response.getContentAsString()).contains("bad_request", "duplicate_parameter");

    MockHttpServletRequest malformed = new MockHttpServletRequest("GET", "/v1/things");
    malformed.setQueryString("account_id=a");
    malformed.addParameter("account_id", "a");
    MockHttpServletResponse refused = new MockHttpServletResponse();
    filter.doFilter(malformed, refused, chain);

    assertThat(refused.getStatus()).isEqualTo(422);
    assertThat(refused.getContentAsString()).contains("validation_failed", "invalid_format");
    assertThat(chain.getRequest()).isNull();
  }

  private void authenticationSucceeds() {
    UUID organization = UUID.randomUUID();
    CredentialIdentity identity =
        new CredentialIdentity(UUID.randomUUID(), "production", organization, null);
    when(limiter.consume(identity)).thenReturn(new RateLimitDecision.Unlimited());
    when(authenticator.authenticate(any(), any(), any()))
        .thenAnswer(call -> {
          assertThat(call.getArgument(2, CredentialCheckpoint.class).admit(identity)).isTrue();
          return new Authenticated(
              new RequestActor(
                  identity.credentialId(),
                  TenantScope.org("production", organization),
                  null,
                  Set.of()));
        });
  }

  private void authenticationFails(@Nullable String keyId) {
    when(authenticator.authenticate(any(), any(), any()))
        .thenAnswer(call -> {
          call.getArgument(2, CredentialCheckpoint.class).failed(keyId);
          return Refusal.UNAUTHENTICATED;
        });
  }
}
