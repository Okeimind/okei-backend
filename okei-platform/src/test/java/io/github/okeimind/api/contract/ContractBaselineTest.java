package io.github.okeimind.api.contract;

import static io.github.okeimind.api.contract.OpenApiConformanceTest.node;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A referência da comparação é um commit: nada que a própria mudança edite a altera, e a que não
 * existe reprova.
 */
class ContractBaselineTest {

  /** Quebra usada para ver se a comparação foi feita: a operação sai do contrato. */
  private static final Consumer<OpenApiContract> REMOVE_USAGE =
      contract -> node(contract, "/paths").remove("/usage");

  private static final String REMOVED = "GET /v1/usage (getUsage): the operation removed";

  @TempDir private Path temporary;
  private ContractRepository repository;

  @BeforeEach
  void commitTheContract() throws Exception {
    repository = ContractRepository.create(Files.createDirectory(temporary.resolve("repo")));
  }

  @Test
  void workingTreeIsComparedWithTheCommitOfTheReference() throws Exception {
    assertThat(repository.against("main").breaks()).isEmpty();

    repository.change(REMOVE_USAGE);

    assertThat(repository.against("main").breaks())
        .extracting(Object::toString)
        .containsExactly(REMOVED);
    assertThat(repository.against("main").description())
        .isEqualTo(
            "Contract: compared with "
                + repository.git("rev-parse", "main").substring(0, 12)
                + ", 1 incompatible changes");
  }

  /** O commit da mudança não leva a referência junto, seja qual for o arquivo que ele edite. */
  @Test
  void theCommitOfTheChangeDoesNotMoveTheReference() throws Exception {
    repository.git("checkout", "-q", "-b", "change");
    repository.change(REMOVE_USAGE);
    String changed = Files.readString(repository.dir().resolve(OpenApiContract.LOCATION));
    repository.write("docs/api/openapi-baseline.yaml", changed);
    repository.write("docs/api/baseline/openapi.yaml", changed);
    repository.write("docs/api/baseline-ref.txt", "change\n");
    repository.commit();

    assertThat(repository.against("main").breaks()).hasSize(1);
    assertThat(repository.against("change").breaks()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "release",
        "origin/main",
        "0000000000000000000000000000000000000000",
        "",
        " ",
        "--all"
      })
  void aReferenceThatDoesNotExistFails(String reference) {
    assertThatThrownBy(() -> repository.against(reference))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("'" + reference + "' is not a commit")
        .hasMessageContaining(ContractBaseline.PROPERTY);
  }

  /**
   * Com enxertos no repositório, o git avisa na saída de erro a cada commit lido, e termina bem.
   */
  @Test
  void aWarningFromGitDoesNotEnterTheReference() throws Exception {
    String commit = repository.git("rev-parse", "HEAD");
    repository.write(".git/info/grafts", commit);
    String quiet = repository.git("rev-parse", "--verify", "--quiet", "HEAD^{commit}");
    assertThat(quiet).endsWith(commit).isNotEqualTo(commit);

    ContractBaseline read = ContractBaseline.read(repository.dir(), "main");

    assertThat(read.commit()).isEqualTo(commit.strip());
    assertThat(read.contract()).contains(OpenApiContract.load().text());
  }

  @Test
  void theFirstContractPassesAndSaysThatThereIsNoEarlierVersion() throws Exception {
    ContractRepository first =
        ContractRepository.empty(Files.createDirectory(temporary.resolve("first")));
    first.write(OpenApiContract.LOCATION, OpenApiContract.load().text());
    first.write(Changelog.LOCATION, ContractRepository.realChangelog());

    ContractHistory history = first.against("main");

    assertThat(history.breaks()).isEmpty();
    assertThat(history.changelogProblems()).isEmpty();
    assertThat(history.description()).startsWith("Contract: no earlier version in ");
  }

  /**
   * O repositório que perdeu um objeto não é um commit sem contrato: a comparação passaria como a
   * do primeiro contrato, sem comparar nada.
   */
  @ParameterizedTest
  @ValueSource(strings = {"docs", "docs/api", OpenApiContract.LOCATION, Changelog.LOCATION})
  void aReferenceThatCannotBeReadFails(String lost) throws Exception {
    String object = repository.git("rev-parse", "HEAD:" + lost).strip();
    Files.delete(
        repository
            .dir()
            .resolve(".git/objects")
            .resolve(object.substring(0, 2))
            .resolve(object.substring(2)));

    assertThatThrownBy(() -> repository.against("main"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("cannot read docs/api/")
        .hasMessageContaining("git exited with");
  }

  /** Um commit que tem a pasta e o changelog, mas ainda não o contrato, não é erro. */
  @Test
  void aCommitWithoutTheContractIsTheFirstVersion() throws Exception {
    repository.git("rm", "-q", OpenApiContract.LOCATION);
    repository.commit();

    ContractBaseline read = ContractBaseline.read(repository.dir(), "main");

    assertThat(read.contract()).isEmpty();
    assertThat(read.changelog()).isPresent();
  }

  /** O caminho parte da raiz do commit, e não da pasta em que o git roda. */
  @Test
  void theContractIsFoundFromAFolderOfTheRepository() {
    ContractBaseline read = ContractBaseline.read(repository.dir().resolve("docs"), "main");

    assertThat(read.contract()).contains(OpenApiContract.load().text());
    assertThat(read.changelog()).isPresent();
  }

  /** O que o CI usa: a branch de destino no remoto e o commit anterior ao push. */
  @Test
  void branchHashTagAndRemoteBranchAreReferences() throws Exception {
    String before = repository.git("rev-parse", "HEAD").strip();
    repository.git("tag", "-a", "v1", "-m", "teste");
    Path clone = temporary.resolve("clone");
    repository.git("clone", "-q", repository.dir().toString(), clone.toString());
    ContractRepository cloned = ContractRepository.at(clone);
    cloned.change(REMOVE_USAGE);
    cloned.commit();

    for (String reference : new String[] {"origin/main", before, before.substring(0, 12), "v1"}) {
      assertThat(cloned.against(reference).breaks()).as(reference).hasSize(1);
      assertThat(ContractBaseline.read(clone, reference).commit()).as(reference).isEqualTo(before);
    }
    assertThat(cloned.against("main").breaks()).isEmpty();
  }

  @Test
  void theReferenceComesFromThePropertyAndTheBlankOneIsKept() {
    Properties properties = new Properties();
    assertThat(ContractBaseline.reference(properties)).isEqualTo("main");

    properties.setProperty("okei.contract.baseline-ref", "origin/main");
    assertThat(ContractBaseline.reference(properties)).isEqualTo("origin/main");

    properties.setProperty("okei.contract.baseline-ref", "");
    assertThat(ContractBaseline.reference(properties)).isEmpty();
  }
}
