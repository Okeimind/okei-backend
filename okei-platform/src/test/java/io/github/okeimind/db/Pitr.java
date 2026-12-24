package io.github.okeimind.db;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Restauração para um ponto no tempo (PITR) de um PostgreSQL de teste, com backup-base e WAL
 * arquivado, dentro do próprio contêiner.
 *
 * <p>O contêiner sobe com {@code archive_mode=on} e copia cada segmento de WAL completo para {@code
 * /tmp/wal-archive}. {@link #baseBackup()} roda o {@code pg_basebackup}. {@link #restorePoint}
 * marca um ponto com {@code pg_create_restore_point}. {@link #restore} copia o backup-base para um
 * diretório novo, configura {@code restore_command} e {@code recovery_target_name}, e sobe um
 * segundo servidor no mesmo contêiner, noutra porta, que reaplica o WAL arquivado até o ponto e é
 * promovido. O servidor original continua no ar, com o estado atual; o restaurado é o banco "como
 * era" no ponto, com os mesmos papéis e senhas.
 */
public final class Pitr {

  /** Portas internas reservadas para os servidores restaurados. */
  public static final int[] RESTORE_PORTS = {5433, 5434, 5435, 5436};

  /** Diretório do WAL arquivado, dentro do contêiner. */
  public static final String ARCHIVE = "/tmp/wal-archive";

  /** Diretório do backup-base, dentro do contêiner. */
  public static final String BASE = "/tmp/pitr/base";

  private static final Pattern NAME = Pattern.compile("[a-z0-9_]{1,60}");

  private final PostgreSQLContainer container;
  private final AtomicInteger restores = new AtomicInteger();
  private boolean backedUp;

  public Pitr(PostgreSQLContainer container) {
    this.container = container;
  }

  /** Configura o contêiner (ainda não iniciado) para arquivar o WAL e expor as portas extras. */
  public static PostgreSQLContainer archiving(PostgreSQLContainer container, String... extraArgs) {
    String[] base = {
      "postgres",
      "-c",
      "wal_level=replica",
      "-c",
      "archive_mode=on",
      "-c",
      "archive_command=mkdir -p "
          + ARCHIVE
          + " && test ! -f "
          + ARCHIVE
          + "/%f && cp %p "
          + ARCHIVE
          + "/%f"
    };
    String[] command = new String[base.length + extraArgs.length];
    System.arraycopy(base, 0, command, 0, base.length);
    System.arraycopy(extraArgs, 0, command, base.length, extraArgs.length);
    container.withCommand(command);
    for (int port : RESTORE_PORTS) {
      container.addExposedPort(port);
    }
    return container;
  }

  /** Backup-base do cluster inteiro. Precisa vir antes dos pontos de restauração. */
  public void baseBackup() {
    exec(
        "pg_basebackup -h /var/run/postgresql -U "
            + container.getUsername()
            + " -D "
            + BASE
            + " -X stream -c fast");
    backedUp = true;
  }

  /** Marca um ponto de restauração com nome. */
  public void restorePoint(String name) throws SQLException {
    requireName(name);
    try (Connection admin = admin(container.getJdbcUrl());
        PreparedStatement statement = admin.prepareStatement("SELECT pg_create_restore_point(?)")) {
      statement.setString(1, name);
      statement.execute();
    }
  }

  /**
   * Fecha o segmento de WAL corrente e espera o arquivamento dele, para que tudo o que foi gravado
   * até aqui possa ser reaplicado.
   */
  public void archiveCurrentWal() throws SQLException, InterruptedException {
    try (Connection admin = admin(container.getJdbcUrl());
        Statement statement = admin.createStatement()) {
      String segment;
      try (ResultSet result = statement.executeQuery("SELECT pg_walfile_name(pg_switch_wal())")) {
        result.next();
        segment = result.getString(1);
      }
      // Espera por um processo externo (o arquivador), sem asserção de tempo
      long deadline = System.nanoTime() + 60_000_000_000L;
      while (true) {
        try (ResultSet result =
            statement.executeQuery("SELECT last_archived_wal FROM pg_stat_archiver")) {
          result.next();
          String last = result.getString(1);
          if (last != null && last.compareTo(segment) >= 0) {
            return;
          }
        }
        if (System.nanoTime() > deadline) {
          throw new IllegalStateException("WAL segment was not archived in time");
        }
        Thread.sleep(50);
      }
    }
  }

  /**
   * Sobe um servidor restaurado até o ponto com nome e devolve a URL JDBC do banco pedido nele. O
   * servidor só é devolvido depois de promovido, já aceitando escrita.
   */
  public String restore(String pointName, String database)
      throws SQLException, InterruptedException {
    requireName(pointName);
    if (!backedUp) {
      throw new IllegalStateException("base backup missing");
    }
    int n = restores.getAndIncrement();
    if (n >= RESTORE_PORTS.length) {
      throw new IllegalStateException("no restore port left");
    }
    int port = RESTORE_PORTS[n];
    String dir = "/tmp/pitr/restore-" + n;
    exec(
        "cp -a "
            + BASE
            + " "
            + dir
            + " && chmod 700 "
            + dir
            + " && touch "
            + dir
            + "/recovery.signal"
            + " && printf \"%s\\n\" \"restore_command = 'cp "
            + ARCHIVE
            + "/%f %p'\" \"recovery_target_name = '"
            + pointName
            + "'\" \"recovery_target_action = 'promote'\" \"port = "
            + port
            + "\" >> "
            + dir
            + "/postgresql.auto.conf"
            + " && pg_ctl -D "
            + dir
            + " -l "
            + dir
            + ".log -w -t 120 start");
    String url =
        "jdbc:postgresql://"
            + container.getHost()
            + ":"
            + container.getMappedPort(port)
            + "/"
            + database;
    waitForPromotion(url);
    return url;
  }

  private void waitForPromotion(String url) throws SQLException, InterruptedException {
    long deadline = System.nanoTime() + 120_000_000_000L;
    while (true) {
      try (Connection admin = admin(url);
          Statement statement = admin.createStatement();
          ResultSet result = statement.executeQuery("SELECT pg_is_in_recovery()")) {
        result.next();
        if (!result.getBoolean(1)) {
          return;
        }
      }
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("restored server was not promoted in time");
      }
      Thread.sleep(50);
    }
  }

  private Connection admin(String url) throws SQLException {
    return DriverManager.getConnection(url, container.getUsername(), container.getPassword());
  }

  private void exec(String script) {
    try {
      ExecResult result = container.execInContainerWithUser("postgres", "bash", "-c", script);
      if (result.getExitCode() != 0) {
        throw new IllegalStateException(
            "command failed in the container (exit "
                + result.getExitCode()
                + "): "
                + result.getStderr());
      }
    } catch (IOException e) {
      throw new IllegalStateException("exec failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("exec interrupted", e);
    }
  }

  private static void requireName(String name) {
    if (!NAME.matcher(name).matches()) {
      throw new IllegalArgumentException("invalid restore point name");
    }
  }
}
