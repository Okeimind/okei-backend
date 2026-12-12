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
 * <p>Chave: segmentos separados por {@code /}, cada um com letras minúsculas, dígitos, {@code .},
 * {@code _} e {@code -}, sem começar por ponto.
 */
public final class WormStore {

  private static final Pattern KEY =
      Pattern.compile("[a-z0-9][a-z0-9_.-]*(/[a-z0-9][a-z0-9_.-]*)*");
  private static final String TEMP_DIR = ".incoming";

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
    Path target = resolve(key);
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
      throw new WormViolationException("object already exists; overwrite refused");
    } catch (IOException e) {
      throw new UncheckedIOException("WORM write failed", e);
    }
  }

  /** Remoção nunca é aceita. */
  public void delete(String key) {
    resolve(key);
    throw new WormViolationException("delete refused");
  }

  public boolean exists(String key) {
    return Files.isRegularFile(resolve(key));
  }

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
