package io.github.okeimind.shared;

import java.util.List;
import java.util.Optional;

/**
 * Armazenamento WORM: cada chave recebe um objeto uma vez e ele nunca muda.
 *
 * <p>Com Object Lock, o bucket tem versionamento: uma gravação sem condição numa chave que já
 * existe cria uma versão nova em vez de sobrescrever. A porta grava só se a chave não existir e
 * lista as versões de uma chave; quem lê a WORM para provar algo usa a versão mais antiga e trata
 * mais de uma versão como adulteração.
 *
 * <p>A porta não tem método de apagar, de mudar retenção nem de configurar o bucket. Tem duas
 * consultas só de leitura: a retenção de uma versão ({@link #retention}) e a configuração de
 * bloqueio do bucket de um ambiente ({@link #bucketLock}), que a subida do {@code worker} e a
 * verificação completa conferem contra o modo compliance ({@link WormCompliance}). Cada módulo
 * monta só as chaves do próprio prefixo.
 *
 * <p>Chave: segmentos separados por {@code /}, cada um com letras minúsculas, dígitos, {@code .},
 * {@code _} e {@code -}, começando por letra ou dígito. Barra no início ou no fim, segmento vazio,
 * {@code ..} e maiúsculas são recusados ({@link #requireValidKey}).
 */
public interface WormPort {

  /** Tamanho máximo da chave, em caracteres. */
  int MAX_KEY_LENGTH = 512;

  /**
   * Grava o objeto só se a chave não existir.
   *
   * @return o identificador da versão gravada; opaco no provedor
   * @throws WormObjectExistsException se a chave já existe; o primeiro conteúdo fica
   * @throws InvalidWormKeyException se a chave não é válida
   */
  String putIfAbsent(String key, byte[] content);

  /** Conteúdo de uma versão da chave; vazio se a chave ou a versão não existe. */
  Optional<byte[]> read(String key, String versionId);

  /**
   * Chaves que começam pelo prefixo, em ordem crescente, sem objetos temporários. O prefixo vazio
   * lista tudo.
   */
  List<String> list(String prefix);

  /** Identificadores das versões da chave, da mais antiga para a mais nova; vazia se não existe. */
  List<String> versions(String key);

  /**
   * Retenção de uma versão da chave (modo e fim), como o provedor reporta; vazia se a chave ou a
   * versão não existe. Só leitura.
   *
   * @throws InvalidWormKeyException se a chave não é válida
   */
  Optional<WormRetention> retention(String key, String versionId);

  /**
   * Configuração de bloqueio de objeto do bucket do ambiente (modo e retenção padrão), como o
   * provedor reporta. Só leitura.
   */
  WormBucketLock bucketLock(WormEnvironment environment);

  /**
   * Confere a chave.
   *
   * @throws InvalidWormKeyException se a chave não segue a regra descrita na interface
   */
  static void requireValidKey(String key) {
    if (key.length() > MAX_KEY_LENGTH || key.contains("..") || !key.matches(KEY_PATTERN)) {
      throw new InvalidWormKeyException();
    }
  }

  /**
   * Segmentos com minúsculas, dígitos, ponto, sublinhado e hífen, começando por letra ou dígito.
   */
  String KEY_PATTERN = "[a-z0-9][a-z0-9_.-]*(/[a-z0-9][a-z0-9_.-]*)*";
}
