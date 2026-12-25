package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.iam.GeneratedApiKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class SecureApiKeyGeneratorTest {

  /** Formato fixo no teste, independente das constantes da classe. */
  private static final Pattern KEY =
      Pattern.compile("^ak_(live|test)_([0-9a-f]{32})\\.([A-Za-z0-9_-]{43})$");

  private static final int GENERATIONS = 10_000;

  private final SecureApiKeyGenerator generator = new SecureApiKeyGenerator();

  private static Matcher parse(GeneratedApiKey generated) {
    Matcher matcher = KEY.matcher(generated.key().reveal());
    assertThat(matcher.matches()).as("formato da chave").isTrue();
    return matcher;
  }

  @ParameterizedTest(name = "{0} -> ak_{1}_")
  @CsvSource({"production, live", "sandbox, test"})
  void prefixIsAlwaysTheOneOfTheEnvironmentReceived(String environment, String marker) {
    for (int i = 0; i < 100; i++) {
      GeneratedApiKey generated = generator.generate(environment);
      Matcher key = parse(generated);

      assertThat(key.group(1)).isEqualTo(marker);
      assertThat(generated.environment()).isEqualTo(environment);
      assertThat(key.group(2)).isEqualTo(generated.keyId());
    }
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "Production",
        "PRODUCTION",
        "Sandbox",
        " production",
        "production ",
        "live",
        "test",
        "staging",
        "local"
      })
  void environmentOutsideTheSetIsRefusedWithAFixedMessage(String environment) {
    assertThatThrownBy(() -> generator.generate(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("environment must be production or sandbox");
  }

  @Test
  void secretHas256BitsInBase64UrlWithoutPaddingAndTheHashIsItsSha256() throws Exception {
    GeneratedApiKey generated = generator.generate("production");
    String secret = parse(generated).group(3);

    assertThat(secret).hasSize(43).doesNotContain("=", "+", "/");
    assertThat(Base64.getUrlDecoder().decode(secret)).hasSize(32);
    assertThat(generated.secretHash().bytes())
        .hasSize(32)
        .isEqualTo(
            MessageDigest.getInstance("SHA-256")
                .digest(secret.getBytes(StandardCharsets.US_ASCII)));
  }

  /**
   * O {@code key_id} e o segredo saem do {@link SecureRandom} que o gerador recebe: 16 bytes para o
   * {@code key_id} e 32 para o segredo, nessa ordem, e mais nada.
   */
  @Test
  void keyIdAndSecretAreTheBytesDrawnFromTheSecureRandom() {
    List<byte[]> drawn = new ArrayList<>();
    SecureRandom recording =
        new SecureRandom() {
          @Override
          public void nextBytes(byte[] bytes) {
            super.nextBytes(bytes);
            drawn.add(bytes.clone());
          }
        };

    GeneratedApiKey generated = new SecureApiKeyGenerator(recording).generate("sandbox");
    Matcher key = parse(generated);

    assertThat(drawn).hasSize(2);
    assertThat(drawn.get(0)).hasSize(16);
    assertThat(drawn.get(1)).hasSize(32);
    assertThat(key.group(2)).isEqualTo(HexFormat.of().formatHex(drawn.get(0)));
    assertThat(Base64.getUrlDecoder().decode(key.group(3))).isEqualTo(drawn.get(1));
  }

  /**
   * Em 10.000 gerações não há repetição, nem prefixo comum além do formato, nem ordem monotônica.
   * Um {@code key_id} de contador, de relógio ou de UUIDv7 repete o prefixo e sai em ordem.
   */
  @Test
  void tenThousandKeyIdsHaveNoRepetitionNoCommonPrefixAndNoOrder() {
    List<String> keyIds = new ArrayList<>();
    Set<String> secrets = new HashSet<>();
    for (int i = 0; i < GENERATIONS; i++) {
      Matcher key = parse(generator.generate(i % 2 == 0 ? "production" : "sandbox"));
      keyIds.add(key.group(2));
      secrets.add(key.group(3));
    }

    assertThat(new HashSet<>(keyIds)).hasSize(GENERATIONS);
    assertThat(secrets).hasSize(GENERATIONS);
    assertThat(commonPrefix(keyIds)).isEmpty();
    assertThat(keyIds.stream().map(id -> id.charAt(0)).distinct()).hasSize(16);
    assertThat(keyIds).isNotEqualTo(keyIds.stream().sorted().toList());
    assertThat(keyIds)
        .isNotEqualTo(keyIds.stream().sorted(java.util.Comparator.reverseOrder()).toList());
    long ascending = 0;
    for (int i = 1; i < keyIds.size(); i++) {
      if (keyIds.get(i).compareTo(keyIds.get(i - 1)) > 0) {
        ascending++;
      }
    }
    // Sequência sem ordem: perto de metade dos pares sobe. O intervalo é largo e não falha por
    // acaso; um contador ou relógio dá perto de 100%.
    assertThat(ascending).isBetween(4_000L, 6_000L);
  }

  private static String commonPrefix(List<String> values) {
    String prefix = values.getFirst();
    for (String value : values) {
      int length = 0;
      while (length < prefix.length()
          && length < value.length()
          && prefix.charAt(length) == value.charAt(length)) {
        length++;
      }
      prefix = prefix.substring(0, length);
    }
    return prefix;
  }

  /**
   * Nenhum evento de log na thread do gerador, em nenhum logger, no caminho de sucesso e no de
   * recusa.
   */
  @Test
  void generatorWritesNothingToTheLog() {
    List<ILoggingEvent> events =
        eventsOfThisThread(() -> {
          for (int i = 0; i < 100; i++) {
            generator.generate("production");
            generator.generate("sandbox");
          }
          assertThatThrownBy(() -> generator.generate("staging"))
              .isInstanceOf(IllegalArgumentException.class);
        });

    assertThat(events).isEmpty();
  }

  /**
   * Isca: outra thread da JVM, como a de um pool aberto por outro teste, grava em DEBUG enquanto o
   * gerador roda. O evento chega ao appender e não é do gerador.
   */
  @Test
  void anotherThreadLoggingWhileTheGeneratorRunsIsNotCounted() {
    AtomicBoolean captured = new AtomicBoolean();

    List<ILoggingEvent> events =
        eventsOfThisThread(() -> {
          generator.generate("production");
          captured.set(logFromAnotherThread());
          generator.generate("sandbox");
        });

    assertThat(captured).as("o evento da outra thread passou pelo appender").isTrue();
    assertThat(events).isEmpty();
  }

  /** Controle: um evento do logger do gerador, na thread do teste, é contado em qualquer nível. */
  @ParameterizedTest
  @EnumSource(org.slf4j.event.Level.class)
  void anEventOfTheGeneratorIsCounted(org.slf4j.event.Level level) {
    List<ILoggingEvent> events =
        eventsOfThisThread(() -> {
          generator.generate("production");
          LoggerFactory.getLogger(SecureApiKeyGenerator.class).atLevel(level).log("bait");
        });

    assertThat(events).extracting(ILoggingEvent::getFormattedMessage).containsExactly("bait");
  }

  /** Grava em DEBUG numa thread nova e diz se o evento passou pelo logger raiz. */
  private static boolean logFromAnotherThread() {
    String thread = "neighbour-pool";
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    root().addAppender(appender);
    try {
      Thread neighbour =
          Thread.ofPlatform()
              .name(thread)
              .start(() -> LoggerFactory.getLogger("com.example.Pool").debug("keepalive"));
      neighbour.join();
      return appender.list.stream().anyMatch(event -> event.getThreadName().equals(thread));
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      return false;
    } finally {
      root().detachAppender(appender);
    }
  }

  /**
   * Eventos de qualquer logger gravados por esta thread durante a ação, com o raiz em {@code ALL}.
   * A JVM do Surefire é a mesma para todas as classes, e a thread de outro teste pode gravar no
   * meio; o gerador roda só na thread de quem chama.
   */
  private static List<ILoggingEvent> eventsOfThisThread(Runnable action) {
    Logger root = root();
    Level previous = root.getLevel();
    Thread caller = Thread.currentThread();
    List<ILoggingEvent> events = new ArrayList<>();
    // O append roda na thread que gravou o evento
    AppenderBase<ILoggingEvent> appender =
        new AppenderBase<>() {
          @Override
          protected void append(ILoggingEvent event) {
            if (Thread.currentThread() == caller) {
              events.add(event);
            }
          }
        };
    appender.setContext(root.getLoggerContext());
    appender.start();
    root.addAppender(appender);
    root.setLevel(Level.ALL);
    try {
      LoggerFactory.getLogger(SecureApiKeyGeneratorTest.class).trace("probe");
      assertThat(events).as("o appender captura até TRACE").hasSize(1);
      events.clear();

      action.run();

      return List.copyOf(events);
    } finally {
      root.detachAppender(appender);
      root.setLevel(previous);
    }
  }

  private static Logger root() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    return context.getLogger(Logger.ROOT_LOGGER_NAME);
  }
}
