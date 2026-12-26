package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.github.okeimind.iam.ExpiryNotGrantableException;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.RequestedExpiry;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A credencial nova nunca dura mais do que a que a cria ou rotaciona. */
class CredentialExpiryPolicyTest {

  private static final Instant LIMIT = Instant.parse("2026-05-04T10:00:00.500250Z");
  private static final RequestedExpiry NOTHING = new RequestedExpiry.Inherited();
  private static final RequestedExpiry NEVER = new RequestedExpiry.Never();

  private static RequestActor creator(@Nullable Instant expiresAt) {
    return TestActors.expiring(
        UUID.randomUUID(),
        TenantScope.org("production", UUID.randomUUID()),
        null,
        Set.of("credentials:manage"),
        expiresAt);
  }

  private static RequestedExpiry at(Instant instant) {
    return new RequestedExpiry.At(instant);
  }

  private static void assertRefused(
      RequestActor creator, RequestedExpiry requested, @Nullable Instant inherited) {
    assertThatExceptionOfType(ExpiryNotGrantableException.class)
        .isThrownBy(() -> CredentialExpiryPolicy.grant(creator, requested, inherited))
        .satisfies(refused -> {
          assertThat(refused.status()).isEqualTo(ErrorStatus.FORBIDDEN);
          assertThat(refused.code()).isEqualTo("expiry_not_grantable");
          assertThat(refused.fields()).isEmpty();
        });
  }

  @Test
  void withoutARequestTheNewCredentialInherits() {
    assertThat(CredentialExpiryPolicy.grant(creator(LIMIT), NOTHING, LIMIT)).isEqualTo(LIMIT);
    assertThat(CredentialExpiryPolicy.grant(creator(null), NOTHING, null)).isNull();
    assertThat(CredentialExpiryPolicy.grant(creator(null), NOTHING, LIMIT))
        .as("rotação de uma temporária por uma sem prazo")
        .isEqualTo(LIMIT);
    assertThat(CredentialExpiryPolicy.grant(creator(LIMIT), NOTHING, LIMIT.minusSeconds(60)))
        .as("rotação de uma que vence antes")
        .isEqualTo(LIMIT.minusSeconds(60));
  }

  @Test
  void theSameOrAnEarlierInstantIsGranted() {
    assertThat(CredentialExpiryPolicy.grant(creator(LIMIT), at(LIMIT), null)).isEqualTo(LIMIT);
    assertThat(CredentialExpiryPolicy.grant(creator(LIMIT), at(LIMIT.minusSeconds(1)), LIMIT))
        .isEqualTo(LIMIT.minusSeconds(1));
  }

  @ParameterizedTest
  @ValueSource(longs = {1_000, 1_000_000_000, 86_400_000_000_000L})
  void aLaterInstantIsRefused(long nanos) {
    assertRefused(creator(LIMIT), at(LIMIT.plusNanos(nanos)), LIMIT);
  }

  @Test
  void aCredentialWithATermCannotAskForOneWithoutATerm() {
    assertRefused(creator(LIMIT), NEVER, LIMIT);
  }

  /** A rotação não encurta em silêncio o prazo que a antiga tinha. */
  @Test
  void anInheritedTermBeyondTheOneOfTheCreatorIsRefusedAndNotShortened() {
    assertRefused(creator(LIMIT), NOTHING, null);
    assertRefused(creator(LIMIT), NOTHING, LIMIT.plusSeconds(1));
  }

  @Test
  void aCredentialWithoutATermGrantsAnyTermAndNone() {
    assertThat(CredentialExpiryPolicy.grant(creator(null), at(LIMIT), null)).isEqualTo(LIMIT);
    assertThat(CredentialExpiryPolicy.grant(creator(null), NEVER, LIMIT)).isNull();
  }

  /** Os instantes comparados são os que ficam gravados, com precisão de microssegundo. */
  @Test
  void theRequestIsTruncatedToTheDatabasePrecisionBeforeTheComparison() {
    assertThat(CredentialExpiryPolicy.grant(creator(LIMIT), at(LIMIT.plusNanos(999)), null))
        .isEqualTo(LIMIT);
  }
}
