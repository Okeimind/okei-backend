package io.github.okeimind.api.error;

import jakarta.validation.ConstraintViolation;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/**
 * Validador da Bean Validation da aplicação, o mesmo do Spring Boot com uma troca: o nome do campo
 * de cada violação é montado pelo {@link ViolationPaths}, sem a chave de mapa. A chave vem do
 * cliente; no nome padrão do Spring ela entra entre colchetes, volta no 422 e, com {@code ]} ou
 * {@code [} no texto, faz a leitura do valor rejeitado falhar com uma exceção que traz a chave
 * inteira.
 */
public class KeylessFieldValidator extends LocalValidatorFactoryBean {

  @Override
  protected String determineField(ConstraintViolation<Object> violation) {
    return ViolationPaths.of(violation.getPropertyPath());
  }
}
