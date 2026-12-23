package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.InvalidWormKeyException;
import io.github.okeimind.shared.LocalAdapter;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * {@link WormPort} sobre um diretório local, para o modo local e os testes.
 *
 * <p>A gravação escreve um arquivo temporário em {@code .incoming} e cria a chave com um link
 * físico, que falha se a chave existe: a sobrescrita é recusada e uma queda no meio não deixa
 * objeto parcial na chave. O arquivo fica só para leitura. Outra instância sobre o mesmo diretório
 * vê os mesmos objetos e também recusa a sobrescrita.
 *
 * <p>Cada chave tem uma só versão, com identificador {@code "1"}. A retenção de cada versão e o
 * bloqueio do bucket de cada ambiente saem no modo simulado ({@link WormLockMode#SIMULATED}), sem
 * data, que só vale no modo local. O que este adaptador não prova (imutabilidade diante de quem tem
 * o sistema de arquivos, modo compliance, escrita condicional do provedor, separação por
 * identidade) está em {@code docs/dev/keystore.md}.
 */
@LocalAdapter
public final class LocalWormAdapter implements WormPort {

  static final String FIRST_VERSION = "1";
  static final String TEMPORARY_DIRECTORY = ".incoming";

  private final Path root;
  private final Runnable afterTemporaryWrite;

  public LocalWormAdapter(Path root) {
    this(root, () -> {});
  }

  /** O gancho roda entre o arquivo temporário e o link; os testes simulam a queda com ele. */
  LocalWormAdapter(Path root, Runnable afterTemporaryWrite) {
    this.root = root.toAbsolutePath().normalize();
    this.afterTemporaryWrite = afterTemporaryWrite;
  }

  @Override
  public String putIfAbsent(String key, byte[] content) {
    Path target = resolve(key);
    try {
      Files.createDirectories(target.getParent());
      Path incoming = Files.createDirectories(root.resolve(TEMPORARY_DIRECTORY));
      Path temporary = Files.createTempFile(incoming, "object", ".tmp");
      try {
        Files.write(temporary, content);
        afterTemporaryWrite.run();
        Files.createLink(target, temporary);
      } finally {
        Files.deleteIfExists(temporary);
      }
      if (!target.toFile().setReadOnly()) {
        throw new WormException("WORM object could not be made read-only");
      }
      return FIRST_VERSION;
    } catch (FileAlreadyExistsException e) {
      throw new WormObjectExistsException();
    } catch (IOException e) {
      throw new WormException("WORM write failed", e);
    }
  }

  @Override
  public Optional<byte[]> read(String key, String versionId) {
    Path target = resolve(key);
    if (!FIRST_VERSION.equals(versionId)) {
      return Optional.empty();
    }
    try {
      return Optional.of(Files.readAllBytes(target));
    } catch (NoSuchFileException e) {
      return Optional.empty();
    } catch (IOException e) {
      throw new WormException("WORM read failed", e);
    }
  }

  @Override
  public List<String> list(String prefix) {
    if (!prefix.isEmpty()
        && (prefix.startsWith("/") || prefix.contains("..") || !prefix.matches("[a-z0-9_./-]+"))) {
      throw new InvalidWormKeyException();
    }
    if (!Files.isDirectory(root)) {
      return List.of();
    }
    List<String> keys = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      files
          .filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
          .map(file -> root.relativize(file).toString().replace('\\', '/'))
          .filter(key -> !key.startsWith("."))
          .filter(key -> key.startsWith(prefix))
          .forEach(keys::add);
    } catch (IOException e) {
      throw new WormException("WORM listing failed", e);
    }
    keys.sort(null);
    return List.copyOf(keys);
  }

  @Override
  public List<String> versions(String key) {
    return Files.isRegularFile(resolve(key), LinkOption.NOFOLLOW_LINKS)
        ? List.of(FIRST_VERSION)
        : List.of();
  }

  @Override
  public Optional<WormRetention> retention(String key, String versionId) {
    return versions(key).contains(versionId)
        ? Optional.of(new WormRetention(WormLockMode.SIMULATED, null))
        : Optional.empty();
  }

  @Override
  public WormBucketLock bucketLock(WormEnvironment environment) {
    Objects.requireNonNull(environment, "environment");
    return new WormBucketLock(WormLockMode.SIMULATED, null);
  }

  private Path resolve(String key) {
    WormPort.requireValidKey(key);
    Path path = root.resolve(key).normalize();
    if (!path.startsWith(root) || path.equals(root)) {
      throw new InvalidWormKeyException();
    }
    return path;
  }

  @Override
  public String toString() {
    return "LocalWormAdapter";
  }
}
