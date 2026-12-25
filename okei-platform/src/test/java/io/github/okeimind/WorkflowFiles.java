package io.github.okeimind;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Leitura dos workflows do GitHub Actions em .github/workflows, para os testes do CI. */
final class WorkflowFiles {

  static final Path ROOT =
      Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
          .toAbsolutePath()
          .getParent();

  private WorkflowFiles() {}

  @SuppressWarnings("unchecked")
  static Map<Object, Object> load(String file) throws IOException {
    Path workflow = ROOT.resolve(".github/workflows").resolve(file);
    try (Reader reader = Files.newBufferedReader(workflow, StandardCharsets.UTF_8)) {
      return (Map<Object, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
    }
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  static Map<String, Object> job(Map<Object, Object> workflow, String job) {
    return map(map(workflow.get("jobs")).get(job));
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> steps(Map<Object, Object> workflow, String job) {
    return (List<Map<String, Object>>) job(workflow, job).get("steps");
  }

  /** Os comandos dos passos {@code run} do job, na ordem. */
  static List<String> runs(Map<Object, Object> workflow, String job) {
    return steps(workflow, job).stream()
        .map(step -> step.get("run"))
        .filter(Objects::nonNull)
        .map(run -> run.toString().strip())
        .toList();
  }
}
