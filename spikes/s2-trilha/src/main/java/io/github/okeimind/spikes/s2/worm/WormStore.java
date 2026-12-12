package io.github.okeimind.spikes.s2.worm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Armazenamento "WORM" do spike: um diretório local em que cada objeto é gravado uma vez e nunca
 * mais muda. A regra fica no código desta classe: gravar numa chave que já existe e remover são
 * recusados com {@link WormViolationException}.
 *
 * <p>Prova a lógica de quem usa a estrutura, e não a imutabilidade de um provedor: quem tem acesso
 * ao sistema de arquivos apaga os arquivos. A gravação escreve um arquivo temporário e cria a chave
 * com um link físico, que falha se a chave existe; uma queda no meio não deixa objeto parcial na
 * chave. Os arquivos ficam só para leitura depois de gravados.
 *
 * <p>Versões: o bucket real tem versionamento, e uma gravação sem a condição numa chave que já
 * existe cria uma versão nova em vez de sobrescrever. Aqui a primeira versão é o arquivo da chave,
 * com identificador {@code "1"}, e as versões seguintes ficam em {@code .versions/<chave>/<n>}, com
 * identificador {@code "<n>"}. A operação normal ({@link #putIfAbsent}) nunca cria a segunda
 * versão; só o caminho de teste {@link #appendVersionWithoutCondition} cria, para simular a
 * gravação sem a condição. No provedor, o identificador de versão é opaco.
 *
 * <p>Chave: segmentos separados por {@code /}, cada um com letras minúsculas, dígitos, {@code .},
 * {@code _} e {@code -}, sem começar por ponto. Por isso nenhuma chave cai em {@code .incoming} nem
 * em {@code .versions}.
 */
public final class WormStore {

  private static final Pattern KEY =
      Pattern.compile("[a-z0-9][a-z0-9_.-]*(/[a-z0-9][a-z0-9_.-]*)*");
  private static final String TEMP_DIR = ".incoming";
  private static final String VERSIONS_DIR = ".versions";
  private static final String FIRST_VERSION = "1";

  /** Uma versão de um objeto, com o identificador dado pela estrutura. */
  public record Version(String versionId, byte[] content) {}

  private final Path root;

  public WormStore(Path root) {
    this.root = root.toAbsolutePath().normalize();
    try {
      Files.createDirectories(this.root.resolve(TEMP_DIR));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot create the WORM directory", e);
    }
  }

  /**
   * Grava o objeto na chave.
   *
   * @throws WormViolationException se a chave já existe
   */
  public void put(String key, byte[] content) {
    putIfAbsent(key, content);
  }

  /**
   * Grava o objeto só se a chave não existir, como a escrita condicional do provedor.
   *
   * @return o identificador da versão gravada
   * @throws WormViolationException se a chave já existe
   */
  public String putIfAbsent(String key, byte[] content) {
    Path target = resolve(key);
    try {
      writeExclusive(target, content);
    } catch (FileAlreadyExistsException e) {
      throw new WormViolationException("object already exists; overwrite refused");
    }
    return FIRST_VERSION;
  }

  /**
   * Caminho só de teste: acrescenta uma versão a uma chave que já existe, como faria uma gravação
   * sem a condição num bucket versionado. Nenhum código de produção do spike chama este método.
   *
   * @return o identificador da versão nova
   */
  String appendVersionWithoutCondition(String key, byte[] content) {
    Path target = resolve(key);
    if (!Files.isRegularFile(target)) {
      throw new IllegalArgumentException("no object under the key");
    }
    Path dir = versionsDir(key);
    for (int attempt = 0; ; attempt++) {
      String versionId = String.valueOf(versionCount(dir) + 2);
      try {
        writeExclusive(dir.resolve(versionId), content);
        return versionId;
      } catch (FileAlreadyExistsException e) {
        if (attempt > 10) {
          throw new UncheckedIOException("WORM version write failed", e);
        }
      }
    }
  }

  /** Todas as versões da chave, da mais antiga para a mais nova; vazia se a chave não existe. */
  public List<Version> versions(String key) {
    Path target = resolve(key);
    List<Version> versions = new ArrayList<>();
    try {
      versions.add(new Version(FIRST_VERSION, Files.readAllBytes(target)));
    } catch (NoSuchFileException e) {
      return List.of();
    } catch (IOException e) {
      throw new UncheckedIOException("WORM read failed", e);
    }
    Path dir = versionsDir(key);
    int count = versionCount(dir);
    for (int n = 2; n <= count + 1; n++) {
      String versionId = String.valueOf(n);
      try {
        versions.add(new Version(versionId, Files.readAllBytes(dir.resolve(versionId))));
      } catch (IOException e) {
        throw new UncheckedIOException("WORM read failed", e);
      }
    }
    return List.copyOf(versions);
  }

  /** Remoção nunca é aceita. */
  public void delete(String key) {
    resolve(key);
    throw new WormViolationException("delete refused");
  }

  public boolean exists(String key) {
    return Files.isRegularFile(resolve(key));
  }

  /** Conteúdo da primeira versão da chave. */
  public Optional<byte[]> read(String key) {
    try {
      return Optional.of(Files.readAllBytes(resolve(key)));
    } catch (NoSuchFileException e) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("WORM read failed", e);
    }
  }

  /** Chaves que começam pelo prefixo de diretório, em ordem. */
  public List<String> list(String prefix) {
    Path dir = resolve(prefix);
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    List<String> keys = new ArrayList<>();
    try (Stream<Path> files = Files.walk(dir)) {
      files
          .filter(Files::isRegularFile)
          .forEach(file -> keys.add(root.relativize(file).toString().replace('\\', '/')));
    } catch (IOException e) {
      throw new UncheckedIOException("WORM listing failed", e);
    }
    keys.sort(null);
    return keys;
  }

  private void writeExclusive(Path target, byte[] content) throws FileAlreadyExistsException {
    try {
      Files.createDirectories(target.getParent());
      Path temp = Files.createTempFile(root.resolve(TEMP_DIR), "obj", ".tmp");
      try {
        Files.write(temp, content);
        Files.createLink(target, temp);
      } finally {
        Files.deleteIfExists(temp);
      }
      target.toFile().setReadOnly();
    } catch (FileAlreadyExistsException e) {
      throw e;
    } catch (IOException e) {
      throw new UncheckedIOException("WORM write failed", e);
    }
  }

  private Path versionsDir(String key) {
    return root.resolve(VERSIONS_DIR).resolve(key);
  }

  private static int versionCount(Path dir) {
    if (!Files.isDirectory(dir)) {
      return 0;
    }
    try (Stream<Path> files = Files.list(dir)) {
      return (int) files.filter(Files::isRegularFile).count();
    } catch (IOException e) {
      throw new UncheckedIOException("WORM listing failed", e);
    }
  }

  private Path resolve(String key) {
    if (!KEY.matcher(key).matches()) {
      throw new IllegalArgumentException("invalid WORM key");
    }
    Path path = root.resolve(key).normalize();
    if (!path.startsWith(root) || path.equals(root)) {
      throw new IllegalArgumentException("invalid WORM key");
    }
    return path;
  }
}
