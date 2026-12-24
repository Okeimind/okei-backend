package io.github.okeimind.ops.jobs;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.jobs.ChallengeHandler.Outcome;
import io.github.okeimind.ops.jobs.ChallengeHandler.Provider;
import java.io.IOException;
import java.util.HexFormat;
import java.util.Properties;

/**
 * Processo filho que roda um job de três fases e morre sem aviso entre o {@code COMMIT} da primeira
 * fase e a chamada. Recebe a conexão e a chave do HMAC pela entrada padrão.
 */
final class PhasedCrashMain {

  static final int KILLED = 42;

  private PhasedCrashMain() {}

  public static void main(String[] arguments) throws IOException {
    Properties input = new Properties();
    input.load(System.in);
    String type = input.getProperty("type");
    HikariDataSource worker =
        PhasedJobs.pool(input.getProperty("url"), "app_worker", input.getProperty("password"), 1);
    Provider dying =
        new Provider() {
          @Override
          public void beforeSend(Job job) {
            Runtime.getRuntime().halt(KILLED);
          }

          @Override
          public Outcome send(Job job, String value) {
            throw new AssertionError("the process should be dead");
          }
        };
    byte[] key = HexFormat.of().parseHex(input.getProperty("hmac"));
    PhasedJobs.runner(worker, new ChallengeHandler(type, worker, key, 5, dying)).runOnce(type);
  }
}
