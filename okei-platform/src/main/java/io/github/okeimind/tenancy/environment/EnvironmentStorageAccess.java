package io.github.okeimind.tenancy.environment;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.ObjectKeys;
import io.github.okeimind.files.PresignedPut;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.files.StoredObject;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.environment.ObjectKeyRefusedException.Reason;
import java.util.Objects;

/**
 * Acesso ao storage de objetos com o ambiente do escopo de tenant. É o único ponto da aplicação que
 * traduz o ambiente do {@link TenantScope} em {@link StorageEnvironment} e o único que chama a
 * {@link StoragePort}: nenhum método recebe o ambiente como parâmetro.
 *
 * <p>A chave do objeto começa pelo ambiente, com o próprio valor {@code production} ou {@code
 * sandbox}, sem abreviação. Antes de chamar a porta, o componente confere a chave: ela precisa
 * estar no formato de {@link ObjectKeys} e ter como primeiro segmento exatamente o ambiente do
 * escopo. Chave de outro ambiente, sem o segmento de ambiente, com o segmento abreviado, em
 * maiúsculas ou com sufixo é recusada com {@link ObjectKeyRefusedException}, sem chamada à porta.
 *
 * <p>A porta escolhe o bucket pelo par (ambiente, classe) e não tem bucket padrão: sem rota para o
 * par, a operação falha na porta e o componente não tenta outra rota.
 */
public final class EnvironmentStorageAccess {

  private final StoragePort storage;

  public EnvironmentStorageAccess(StoragePort storage) {
    this.storage = Objects.requireNonNull(storage, "storage");
  }

  /**
   * Chave do objeto com o ambiente do escopo no primeiro segmento, seguido dos segmentos pedidos.
   * Os segmentos são identificadores opacos, sem dado pessoal.
   */
  public String key(TenantScope scope, String... segments) {
    Objects.requireNonNull(scope, "scope");
    if (segments.length == 0) {
      throw new ObjectKeyRefusedException(Reason.MALFORMED);
    }
    String key = scope.environment() + "/" + String.join("/", segments);
    environmentOf(scope, key);
    return key;
  }

  /** Grava o objeto no bucket do ambiente do escopo e da classe. */
  public StoredObject put(
      TenantScope scope, DataClass dataClass, String key, byte[] content, String contentType) {
    StorageEnvironment environment = environmentOf(scope, key);
    return storage.put(environment, dataClass, key, content, contentType);
  }

  /** Lê o objeto do bucket do ambiente do escopo e da classe. */
  public byte[] get(TenantScope scope, DataClass dataClass, String key) {
    StorageEnvironment environment = environmentOf(scope, key);
    return storage.get(environment, dataClass, key);
  }

  /** Apaga o objeto do bucket do ambiente do escopo e da classe. */
  public void delete(TenantScope scope, DataClass dataClass, String key) {
    StorageEnvironment environment = environmentOf(scope, key);
    storage.delete(environment, dataClass, key);
  }

  /** URL pré-assinada de PUT no bucket do ambiente do escopo e da classe. */
  public PresignedPut presignPut(TenantScope scope, DataClass dataClass, String key) {
    StorageEnvironment environment = environmentOf(scope, key);
    return storage.presignPut(environment, dataClass, key);
  }

  /**
   * Confere a chave contra o escopo e devolve o ambiente do escopo. O primeiro segmento é comparado
   * com o valor inteiro do ambiente, nunca por prefixo.
   */
  private static StorageEnvironment environmentOf(TenantScope scope, String key) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(key, "key");
    try {
      ObjectKeys.requireValid(key);
    } catch (IllegalArgumentException malformed) {
      throw new ObjectKeyRefusedException(Reason.MALFORMED);
    }
    int slash = key.indexOf('/');
    String first = slash < 0 ? key : key.substring(0, slash);
    boolean knownEnvironment =
        slash > 0
            && (first.equals(StorageEnvironment.PRODUCTION.value())
                || first.equals(StorageEnvironment.SANDBOX.value()));
    if (!knownEnvironment) {
      throw new ObjectKeyRefusedException(Reason.NO_ENVIRONMENT_SEGMENT);
    }
    if (!first.equals(scope.environment())) {
      throw new ObjectKeyRefusedException(Reason.OTHER_ENVIRONMENT);
    }
    return StorageEnvironment.fromValue(scope.environment());
  }
}
