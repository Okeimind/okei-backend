package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Report;
import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Result;
import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Target;
import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Verdict;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * Sonda de Object Lock contra o SeaweedFS do Compose, contra o servidor simulado e, só quando as
 * propriedades da sonda estão configuradas, contra um provedor.
 *
 * <p>O resultado do SeaweedFS não aprova nem reprova: o teste só exige que as nove operações tenham
 * veredito. O relatório de cada execução fica em {@code target/object-lock-probe/}.
 */
class ObjectLockProbeIT {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), ZoneOffset.UTC);

  private static Path module() {
    return Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
  }

  private static void write(String name, Report report) throws IOException {
    Path directory = Files.createDirectories(module().resolve("target/object-lock-probe"));
    Files.writeString(directory.resolve(name), report.text(), StandardCharsets.UTF_8);
    System.out.println(report.text());
  }

  private static Target target(SimulatedS3 server) {
    return new Target(
        server.endpoint(), SimulatedS3.REGION, "probe", "probe-access", "probe-secret", true, 1);
  }

  @Test
  void everyOperationHasAVerdictOnTheComposeServer() throws IOException {
    assertThat(Files.readString(module().toAbsolutePath().getParent().resolve("compose.yaml")))
        .contains("image: " + SeaweedFs.IMAGE);
    try (SeaweedFs seaweed = SeaweedFs.start()) {
      Report report =
          ObjectLockProbe.run(
              new Target(
                  seaweed.endpoint(),
                  SeaweedFs.REGION,
                  "okei-object-lock-probe",
                  seaweed.accessKey,
                  seaweed.secretKey,
                  true,
                  1),
              SeaweedFs.IMAGE);
      write("seaweedfs.txt", report);
      assertThat(report.results())
          .extracting(Result::item)
          .containsExactly('a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i');
    }
  }

  @Test
  void theDocumentedBehaviourMeetsEveryOperation() throws IOException {
    try (SimulatedS3 server = SimulatedS3.start(CLOCK)) {
      Report report = ObjectLockProbe.run(target(server), "servidor simulado");
      write("simulated.txt", report);
      assertThat(report.results()).hasSize(9);
      assertThat(report.results()).allMatch(result -> result.verdict() == Verdict.MEETS);
      assertThat(report.requiredOutOfPlace()).isEmpty();
    }
  }

  /** Controle da sonda: um servidor que apaga a versão protegida e encurta a retenção reprova. */
  @Test
  void aServerThatDeletesOrShortensAProtectedVersionDoesNotMeet() {
    try (SimulatedS3 server = SimulatedS3.start(CLOCK).deletingProtectedVersions()) {
      Report report = ObjectLockProbe.run(target(server), "apaga a versão protegida");
      assertThat(report.verdict('f')).isEqualTo(Verdict.FAILS);
      assertThat(report.requiredOutOfPlace()).contains("(f) não atende");
      assertThat(report.text()).contains("a versão continua legível: não");
    }
    try (SimulatedS3 server = SimulatedS3.start(CLOCK).acceptingShorterRetention()) {
      Report report = ObjectLockProbe.run(target(server), "encurta a retenção");
      assertThat(report.verdict('f')).isEqualTo(Verdict.MEETS);
      assertThat(report.verdict('g')).isEqualTo(Verdict.FAILS);
      assertThat(report.requiredOutOfPlace()).containsExactly("(g) não atende");
    }
  }

  @Test
  void aServerThatIgnoresTheWriteConditionPicksTheUnconditionalMode() {
    try (SimulatedS3 server = SimulatedS3.start(CLOCK).ignoringTheWriteCondition()) {
      Report report = ObjectLockProbe.run(target(server), "ignora a condição");
      assertThat(report.verdict('d')).isEqualTo(Verdict.FAILS);
      assertThat(report.requiredOutOfPlace()).isEmpty();
      assertThat(report.writeMode()).isEqualTo(S3WormProperties.WriteMode.UNCONDITIONAL);
    }
  }

  /** Só com as propriedades da sonda; grava objetos que ficam bloqueados até o fim da retenção. */
  @Test
  void theConfiguredProvider() throws IOException {
    assumeTrue(
        Target.anyConfigured(Target::system),
        "no " + ObjectLockProbe.PREFIX + ".* property: provider not probed");
    Report report =
        ObjectLockProbe.run(Target.from(Target::system), "provedor configurado por propriedades");
    write("provider.txt", report);
    assertThat(report.results()).hasSize(9);
  }
}
