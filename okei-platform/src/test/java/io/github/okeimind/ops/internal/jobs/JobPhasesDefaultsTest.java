package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Prazo padrão da primeira fase: 5 segundos no tratador que não diz outro, na transação que o laço
 * pede, na conta do lease e no guia.
 */
class JobPhasesDefaultsTest {

  private static final Duration DEFAULT = Duration.ofSeconds(5);
  private static final Pattern GUIDE_DEFAULT =
      Pattern.compile("`prepareDeadline\\(\\)`, de (\\d+) segundos se o tratador não disser outro");

  private final PhasedRuns runs = new PhasedRuns();

  @Test
  void handlerThatSaysNothingHasFiveSecondsInTheFirstTransaction() {
    runs.claimOnce(() -> {});

    assertThat(runs.new DefaultDeadlineHandler().prepareDeadline()).isEqualTo(DEFAULT);
    runs.runner(Duration.ofMinutes(1), () -> 0L).runOnce(PhasedRuns.TYPE);

    assertThat(runs.timeouts).containsExactly(5, 3);
  }

  /** Um lease igual à soma não sobe, e um segundo a mais sobe. */
  @Test
  void leaseIsComparedWithTheSumThatUsesTheDefault() {
    Duration sum = DEFAULT.plus(PhasedRuns.CALL).plus(PhasedRuns.APPLY);

    assertThatThrownBy(() -> runs.runner(sum, () -> 0L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("okei.jobs.lease must be longer");
    assertThatCode(() -> runs.runner(sum.plusSeconds(1), () -> 0L)).doesNotThrowAnyException();
  }

  @Test
  void guideSaysTheSameDefault() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    String guide = Files.readString(root.resolve("docs/dev/jobs.md"), StandardCharsets.UTF_8);
    int start = guide.indexOf("\n## O lease e a soma dos prazos\n");
    assertThat(start).isNotNegative();
    Matcher stated =
        GUIDE_DEFAULT.matcher(guide.substring(start, guide.indexOf("\n## ", start + 4)));

    assertThat(stated.find()).isTrue();
    assertThat(stated.group(1)).isEqualTo(Long.toString(DEFAULT.toSeconds()));
  }
}
