package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.support.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** O dono gravado na trava, um por tomada, com a resposta do banco simulada. */
class SchedulerLockOwnerTest {

  private static final String TASK = "audit-anchor";

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  /** Todo texto que os comandos da trava mandaram ao banco. */
  private final List<String> sent = new ArrayList<>();

  @AfterEach
  void restore() {
    ClockProvider.setClock(Clock.systemUTC());
  }

  private LockProvider process() throws SQLException {
    PreparedStatement statement = mock(PreparedStatement.class);
    when(statement.executeUpdate()).thenReturn(1);
    doAnswer(call -> sent.add(call.getArgument(1)))
        .when(statement)
        .setString(anyInt(), anyString());
    Connection connection = mock(Connection.class, RETURNS_DEEP_STUBS);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    DataSource dataSource = mock(DataSource.class);
    when(dataSource.getConnection()).thenReturn(connection);
    return SchedulerLocks.jdbc(dataSource, Clock.systemUTC(), registry, (task, delay) -> {});
  }

  /** O dono que uma tomada mandou ao banco, o mesmo com que a trava é solta. */
  private String ownerOfOneRound(LockProvider process) {
    sent.clear();
    SimpleLock taken =
        process
            .lock(
                new LockConfiguration(
                    ClockProvider.now(), TASK, Duration.ofMinutes(5), Duration.ZERO))
            .orElseThrow();
    String owner = ownerSent();
    sent.clear();
    taken.unlock();
    assertThat(ownerSent()).as("solta com o dono da tomada").isEqualTo(owner);
    return owner;
  }

  /** O único texto enviado além do nome da tarefa; cada parâmetro pode ir mais de uma vez. */
  private String ownerSent() {
    Set<String> owners = new LinkedHashSet<>(sent);
    assertThat(owners.remove(TASK)).as("o nome da tarefa").isTrue();
    assertThat(owners).as("um dono só").hasSize(1);
    return owners.iterator().next();
  }

  @Test
  void noTwoRoundsShareTheOwnerInTheSameProcessOrInAnother() throws SQLException {
    LockProvider process = process();
    List<String> owners =
        List.of(ownerOfOneRound(process), ownerOfOneRound(process), ownerOfOneRound(process()));

    assertThat(owners)
        .doesNotHaveDuplicates()
        .allSatisfy(owner -> assertThat(owner).startsWith(Utils.getHostname() + "-"));
    assertThat(registry.getMeters())
        .isNotEmpty()
        .allSatisfy(meter ->
            assertThat(meter.getId().getTags())
                .as("o dono não vira rótulo")
                .containsExactly(Tag.of("task", TASK)));
  }

  @Test
  void theOwnerFitsTheColumnWithTheWholeSuffix() {
    String longest = "h".repeat(400);

    assertThat(SchedulerLocks.owner(longest)).hasSize(SchedulerLocks.OWNER_LENGTH);
    assertThat(SchedulerLocks.owner(longest)).isNotEqualTo(SchedulerLocks.owner(longest));
  }

  /** Um sufixo encurtado ainda seria aleatório, mas dois donos coincidiriam com mais facilidade. */
  @ParameterizedTest
  @ValueSource(ints = {1, 12, 400})
  void theSuffixIsAWholeRandomUuid(int length) {
    String owner = SchedulerLocks.owner("h".repeat(length));
    String suffix = owner.substring(owner.length() - 36);

    assertThat(UUID.fromString(suffix)).hasToString(suffix);
    assertThat(UUID.fromString(suffix).version()).as("aleatório").isEqualTo(4);
  }
}
