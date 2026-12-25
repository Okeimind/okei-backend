package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * O arquivo de credenciais do papel não chega ao teste que não o declara, exista ou não na máquina.
 * Cada caso importa um arquivo do próprio teste, com o mesmo caminho relativo do da máquina e todas
 * as credenciais do papel.
 */
class MachineCredentialsFilterTest {

  private static final String CANARY = "OKEI_TEST_CANARY";

  private final String canary = UUID.randomUUID().toString();

  @TempDir Path root;

  private Path file;

  /** Fonte vazia: o contexto só carrega a configuração do perfil. */
  static class ConfigurationOnly {}

  @BeforeEach
  void credentials() throws IOException {
    file = Files.createDirectories(root.resolve(".okei-local/roles")).resolve("api.env");
    Files.write(file, List.of(TestEnvironments.UNUSED_LOCAL_CREDENTIALS));
    Files.writeString(
        file, Files.readString(file) + CANARY + "=" + canary + System.lineSeparator());
  }

  private ConfigurableApplicationContext run(String... properties) {
    return new SpringApplicationBuilder(ConfigurationOnly.class)
        .web(WebApplicationType.NONE)
        .profiles("local")
        .properties(TestEnvironments.LOCAL)
        .properties(properties)
        .run("--spring.config.import=" + file.toUri() + "[.properties]");
  }

  @Test
  void aTestWithTheLocalProfileAndNoCredentialsOfItsOwnIsRefusedOnEveryMachine() {
    assertThatThrownBy(() -> run().close())
        .hasMessageStartingWith("Refusing to start: the local profile has no value for ")
        .hasMessageContaining("OKEI_DB_API_PASSWORD");
  }

  @Test
  void aTestWithItsOwnCredentialsStartsWithoutTheOnesOfTheMachine() {
    try (ConfigurableApplicationContext context = run(TestEnvironments.UNUSED_LOCAL_CREDENTIALS)) {
      assertThat(context.getEnvironment().getProperty(CANARY)).isNull();
      assertThat(context.getEnvironment().getProperty("spring.datasource.password"))
          .isEqualTo("unused");
    }
  }

  /** Controle: quem declara o Compose lê o arquivo, e por isso os outros casos provam algo. */
  @Test
  void aTestThatDeclaresTheComposeReadsTheFile() {
    try (ConfigurableApplicationContext context =
        run(MachineCredentialsFilter.USE_MACHINE_CREDENTIALS)) {
      assertThat(context.getEnvironment().getProperty(CANARY)).isEqualTo(canary);
    }
  }
}
