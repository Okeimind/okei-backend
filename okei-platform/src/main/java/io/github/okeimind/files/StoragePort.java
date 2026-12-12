package io.github.okeimind.files;

/**
 * Porta do storage de objetos S3-compatível. Toda operação recebe o ambiente do tenant, a classe de
 * dado e a chave do objeto; o par (ambiente, classe) escolhe a rota na tabela {@code
 * storage_location}, com provedor, endpoint, região e bucket.
 *
 * <p>Sem rota para o par, a operação lança {@link StorageRouteNotFoundException} e nada é gravado:
 * não existe bucket padrão.
 *
 * <p>Quem chama monta a chave. Ela leva só identificadores opacos, sem dado pessoal, por exemplo
 * {@code {ambiente}/{conta}/{envelope}/{documento}/{tipo}}: segmentos separados por {@code /}, cada
 * um com letras ASCII, dígitos, {@code .}, {@code _} ou {@code -}, até 1024 caracteres. Chave fora
 * desse formato é recusada com {@link IllegalArgumentException}.
 *
 * <p>Falha do provedor vira {@link StorageException}.
 */
public interface StoragePort {

  /**
   * Grava o objeto, substituindo o que houver na mesma chave.
   *
   * @return a chave e o id da rota usada, que o registro do arquivo guarda
   */
  StoredObject put(
      StorageEnvironment environment,
      DataClass dataClass,
      String key,
      byte[] content,
      String contentType);

  /**
   * Lê o objeto inteiro.
   *
   * @throws StoredObjectNotFoundException se não houver objeto na chave
   */
  byte[] get(StorageEnvironment environment, DataClass dataClass, String key);

  /** Apaga o objeto. Apagar chave sem objeto não é erro. */
  void delete(StorageEnvironment environment, DataClass dataClass, String key);

  /**
   * Gera uma URL pré-assinada de PUT para o cliente enviar o objeto direto ao storage. O prazo vem
   * da configuração e conta a partir do relógio da aplicação.
   */
  PresignedPut presignPut(StorageEnvironment environment, DataClass dataClass, String key);
}
