package io.github.okeimind.tenancy;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Repositório que lê ou escreve tabela de tenant.
 *
 * <p>Contrato: todo bean do Spring que implementa esta interface recebe um interceptor, e cada
 * chamada a método dele exige, antes de qualquer SQL, as três condições abaixo. Sem elas, a chamada
 * falha com {@link TenantContextException}, e nunca devolve resultado vazio.
 *
 * <ul>
 *   <li>escopo declarado na execução, por {@link TenantContext};
 *   <li>transação ativa;
 *   <li>contexto aberto pelo {@link TenantContext} na transação física corrente, com o mesmo escopo
 *       declarado.
 * </ul>
 *
 * <p>A exceção é o método anotado com {@link Bootstrap}, que chama só função de bootstrap e roda
 * sem contexto de tenant. A instância criada fora do Spring não recebe o interceptor; nela vale só
 * a política do banco.
 */
public interface TenantScoped {

  /**
   * Método que chama só função de bootstrap, a consulta sem contexto de tenant que devolve a
   * identificação necessária para abrir o contexto. O interceptor não o confere. Nenhum outro
   * acesso a tabela pode entrar num método com esta anotação.
   */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target(ElementType.METHOD)
  @interface Bootstrap {}
}
