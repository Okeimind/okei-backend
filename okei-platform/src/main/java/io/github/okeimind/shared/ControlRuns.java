package io.github.okeimind.shared;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Última conclusão dos controles periódicos sem outro estado no banco, na tabela {@code
 * control_run}: a conferência diária da âncora, por ambiente, e o verificador de destruição de
 * chave, com o ambiente {@value #ALL}.
 *
 * <p>O instante é do relógio do banco: quem grava só diz qual controle concluiu, e um gatilho põe a
 * hora. O tempo decorrido sai calculado da consulta que lê a linha, sem o relógio da aplicação.
 *
 * <p>Cada chamada é um comando só, numa conexão própria em autocommit, e nenhuma fica aberta
 * durante a WORM ou o keystore. Falha do banco não derruba o controle: sai no log pela classe da
 * exceção, e o controle segue com o {@link Clock}.
 */
public final class ControlRuns {

  /** Ambiente do controle que não é por ambiente. */
  public static final String ALL = "all";

  private static final Logger LOG = LoggerFactory.getLogger(ControlRuns.class);

  private static final String RECORD =
      "INSERT INTO public.control_run (control, environment) VALUES (?, ?)"
          + " ON CONFLICT (control, environment)"
          + " DO UPDATE SET conclusions = control_run.conclusions + 1"
          + " RETURNING concluded_at";

  private static final String LAST =
      "SELECT concluded_at,"
          + " (EXTRACT(EPOCH FROM pg_catalog.statement_timestamp() - concluded_at)"
          + " * 1000000)::bigint,"
          + " conclusions"
          + " FROM public.control_run WHERE control = ? AND environment = ?";

  /** Controles da tabela. */
  public enum Control {
    ANCHOR_CONFERENCE("anchor_conference"),
    DESTRUCTION_VERIFIER("destruction_verifier");

    private final String value;

    Control(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  /**
   * Uma conclusão gravada.
   *
   * @param elapsed tempo decorrido até a leitura, calculado pelo banco
   * @param count quantas vezes o controle concluiu, contando esta; o banco só a faz avançar
   */
  public record Conclusion(Instant at, Duration elapsed, long count) {}

  private final DataSource dataSource;
  private final Clock clock;

  public ControlRuns(DataSource dataSource, Clock clock) {
    this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Grava que o controle concluiu agora e devolve o instante que o banco gravou. Se a gravação
   * falha, devolve o do {@link Clock}: a linha fica velha, e a próxima subida roda logo.
   */
  public Instant concluded(Control control, String environment) {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement = connection.prepareStatement(RECORD)) {
      statement.setString(1, control.value());
      statement.setString(2, environment);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new SQLException("control run was not recorded", "02000");
        }
        return result.getTimestamp(1).toInstant();
      }
    } catch (SQLException | RuntimeException e) {
      failed(control, environment, "record_failed", e);
      return clock.instant();
    }
  }

  /** Última conclusão gravada, ou vazio sem linha ou com o banco fora do ar. */
  public Optional<Conclusion> last(Control control, String environment) {
    try {
      return read(control, environment);
    } catch (SQLException | RuntimeException e) {
      failed(control, environment, "read_failed", e);
      return Optional.empty();
    }
  }

  /** Como {@link #last}, para quem precisa distinguir o banco fora do ar da falta de linha. */
  Optional<Conclusion> read(Control control, String environment) throws SQLException {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement = connection.prepareStatement(LAST)) {
      statement.setString(1, control.value());
      statement.setString(2, environment);
      try (ResultSet result = statement.executeQuery()) {
        return result.next()
            ? Optional.of(
                new Conclusion(
                    result.getTimestamp(1).toInstant(),
                    Duration.of(result.getLong(2), ChronoUnit.MICROS),
                    result.getLong(3)))
            : Optional.empty();
      }
    }
  }

  /** O controle concluiu, em qualquer instância, depois da conclusão que quem chama conhecia. */
  public boolean concludedAfter(Control control, String environment, @Nullable Instant known) {
    return last(control, environment).filter(last -> !last.at().equals(known)).isPresent();
  }

  static void failed(Control control, String environment, String result, Exception e) {
    LOG.error(
        "control run: control={} environment={} result={} failure={}",
        control.value(),
        environment,
        result,
        e.getClass().getName());
  }

  @Override
  public String toString() {
    return "ControlRuns";
  }
}
