package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Trechos sobre produção e sandbox que precisam continuar no guia de isolamento, no guia do
 * ambiente local e no README. Confere termos-chave na seção certa, sem fixar a frase.
 */
class EnvironmentDocsTest {

  private static final List<String> SANDBOX_BUCKETS =
      List.of(
          "okei-sandbox-documents",
          "okei-sandbox-manifests",
          "okei-sandbox-evidence-images",
          "okei-sandbox-anchors");

  private static String read(String path) throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve(path), StandardCharsets.UTF_8);
  }

  /** Texto da seção que começa no título {@code heading}, até o próximo título de mesmo nível. */
  private static String section(String text, String heading) {
    int start = text.indexOf("\n" + heading + "\n");
    assertThat(start).as("seção %s", heading).isNotNegative();
    String level = heading.substring(0, heading.indexOf(' ') + 1);
    int end = text.indexOf("\n" + level, start + 1);
    return end < 0 ? text.substring(start) : text.substring(start, end);
  }

  @Test
  void isolationGuideHasTheProductionAndSandboxSection() throws IOException {
    String section = section(read("docs/dev/tenant-isolation.md"), "## Produção e sandbox");

    assertThat(section)
        .contains("### Política", "`app.env`", "`WITH CHECK`")
        .contains("### Trio", "(account_id, organization_id, environment)", "`23503`")
        .contains(
            "`V14__file_storage_location_environment.sql`", "`storage_location (id, environment)`")
        .contains("### Credencial", "`resolve_credential`", "`ak_live_`", "`ak_test_`", "404")
        .contains("### Fila", "`claim_jobs`", "`JobRunner`")
        .contains("### Rota de storage", "okei-<ambiente>-<classe>", "bucket padrão")
        .contains(
            "### Componente de acesso",
            "`EnvironmentStorageAccess`",
            "`tenancy.environment`",
            "`ObjectKeyRefusedException`",
            "`production`",
            "`sandbox`")
        .contains("### O que não atravessa", "Limite declarado", "`SCOPE_CHANGED`")
        .contains("### O que uma mudança futura prova", "`EnvironmentCatalogIT`")
        .contains(
            "`SandboxIsolationIT`",
            "`EnvironmentCatalogIT`",
            "`EnvironmentKeyPrefixTest`",
            "`EnvironmentStorageAccessTest`",
            "`EnvironmentStorageIT`",
            "`StorageRoutingIT`");
  }

  @Test
  void localEnvironmentGuideCitesTheSandboxBucketsAndTheComponent() throws IOException {
    String section = section(read("docs/dev/ambiente-local.md"), "## Buckets do S3");

    assertThat(section).contains(SANDBOX_BUCKETS).contains("`EnvironmentStorageAccess`");
  }

  @Test
  void readmeCitesTheSandboxBucketsAndTheComponent() throws IOException {
    String section = section(read("README.md"), "## Storage de objetos");

    assertThat(section)
        .contains("okei-<ambiente>-<classe>")
        .contains(SANDBOX_BUCKETS)
        .contains("`EnvironmentStorageAccess`", "`ObjectKeyRefusedException`")
        .contains("`EnvironmentStorageIT`");
  }
}
