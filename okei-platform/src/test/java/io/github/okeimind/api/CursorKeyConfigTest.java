package io.github.okeimind.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.paging.PagingConfiguration;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.TestEnvironments;
import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

/**
 * Chave do HMAC do cursor na subida. Fora do modo local, no perfil {@code api}: sem a chave, em
 * branco ou com 31 bytes a aplicação não sobe, e a mensagem não traz o valor; com 32 bytes, sobe.
 * No modo local, sem a chave, a aplicação sobe com uma chave gerada; com chave curta, não sobe. Nos
 * outros perfis, sem a chave, a aplicação sobe sem a paginação. Duas propriedades de chave iguais
 * recusam a subida. As chaves nascem por código a cada execução.
 */
class CursorKeyConfigTest {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(PagingConfiguration.class);

  @Test
  void apiProfileOutsideTheLocalModeDoesNotStartWithoutTheKey() {
    api(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .hasMessage(
                  "Refusing to start: okei.api.paging.cursor-key is required outside the local"
                      + " mode in the api profile, with at least 32 bytes");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   "})
  void blankKeyCountsAsMissing(String blank) {
    api(TestEnvironments.OUTSIDE_LOCAL_MODE, HmacKeys.CURSOR_KEY + "=" + blank)
        .run(context ->
            assertThat(context.getStartupFailure())
                .rootCause()
                .hasMessageContaining("is required outside the local mode"));
  }

  @Test
  void keyOfThirtyOneBytesDoesNotStartAndTheMessageHasNoValue() {
    String key = text(31);

    api(TestEnvironments.OUTSIDE_LOCAL_MODE, HmacKeys.CURSOR_KEY + "=" + key)
        .run(context -> {
          assertThat(context).hasFailed();
          Throwable failure = context.getStartupFailure();
          assertThat(failure)
              .rootCause()
              .hasMessage(
                  "Refusing to start: okei.api.paging.cursor-key must have at least 32 bytes");
          for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertThat(String.valueOf(cause.getMessage())).doesNotContain(key);
          }
        });
  }

  @Test
  void keyOfThirtyOneBytesInTwoByteCharactersCountsBytes() {
    // 16 caracteres de dois bytes: 32 bytes, aceito; 15 e um ASCII: 31 bytes, recusado.
    api(TestEnvironments.OUTSIDE_LOCAL_MODE, HmacKeys.CURSOR_KEY + "=" + "é".repeat(16))
        .run(context -> assertThat(context).hasNotFailed());
    api(TestEnvironments.OUTSIDE_LOCAL_MODE, HmacKeys.CURSOR_KEY + "=" + "é".repeat(15) + "a")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void keyOfThirtyTwoBytesStarts() {
    api(TestEnvironments.OUTSIDE_LOCAL_MODE, HmacKeys.CURSOR_KEY + "=" + text(32))
        .run(
            context -> assertThat(context).hasNotFailed().hasSingleBean(PagingConfiguration.class));
    api(TestEnvironments.OUTSIDE_LOCAL_MODE, TestCursorKeys.property())
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void localModeStartsWithoutTheKeyAndRefusesAShortOne() {
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("api", "test"))
        .withPropertyValues(TestEnvironments.TEST)
        .run(context -> assertThat(context).hasNotFailed());
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("local", "api"))
        .withPropertyValues(TestEnvironments.LOCAL, HmacKeys.CURSOR_KEY + "=" + text(31))
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void localModeGeneratesANewKeyAtEveryStart() {
    MockEnvironment environment = new MockEnvironment().withProperty("okei.environment", "test");
    environment.setActiveProfiles("test");

    Optional<byte[]> first = HmacKeys.resolve(environment, HmacKeys.CURSOR_KEY);
    Optional<byte[]> second = HmacKeys.resolve(environment, HmacKeys.CURSOR_KEY);

    assertThat(first).get().satisfies(key -> assertThat(key).hasSize(32));
    assertThat(first.orElseThrow()).isNotEqualTo(second.orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal", "validator"})
  void rolesThatDoNotServeTheApiStartWithoutTheKey(String role) {
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(role))
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void applicationInTheApiProfileDoesNotStartWithoutTheKey() {
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .initializers(KeystoreTestSupport.inMemoryKms())
            .profiles("api")
            .web(WebApplicationType.NONE);

    assertThatThrownBy(() -> application.run().close())
        .rootCause()
        .hasMessageContaining("okei.api.paging.cursor-key is required outside the local mode");
  }

  @Test
  void twoKeyPropertiesWithTheSameValueAreRefusedWithoutTheValue() {
    String key = text(40);
    MockEnvironment same =
        new MockEnvironment()
            .withProperty("okei.api.first-key", key)
            .withProperty("okei.api.second-key", key);
    MockEnvironment different =
        new MockEnvironment()
            .withProperty("okei.api.first-key", key)
            .withProperty("okei.api.second-key", text(40));
    MockEnvironment one = new MockEnvironment().withProperty("okei.api.first-key", key);
    List<String> properties = List.of("okei.api.first-key", "okei.api.second-key");

    assertThatThrownBy(() -> HmacKeys.requireDistinct(same, properties))
        .hasMessage(
            "Refusing to start: okei.api.first-key and okei.api.second-key must be different keys")
        .message()
        .doesNotContain(key);
    HmacKeys.requireDistinct(different, properties);
    HmacKeys.requireDistinct(one, properties);
  }

  @Test
  void cursorKeyIsTheOnlyApiKeyPropertyForNow() {
    assertThat(HmacKeys.PROPERTIES).containsExactly("okei.api.paging.cursor-key");
  }

  private ApplicationContextRunner api(String... properties) {
    return runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("api"))
        .withPropertyValues(properties);
  }

  /** Texto ASCII aleatório com o número de bytes pedido. */
  private static String text(int bytes) {
    StringBuilder text = new StringBuilder(bytes);
    for (int i = 0; i < bytes; i++) {
      text.append((char) ('a' + RANDOM.nextInt(26)));
    }
    return text.toString();
  }
}
