package io.github.okeimind.notifications;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marca o adaptador de um provedor real de e-mail ou SMS. A subida é recusada se um bean com esta
 * anotação existir com {@code okei.environment} igual a {@code local}, {@code test} ou {@code
 * integration}: nesses ambientes, a mensagem vai só ao sink. Sem a anotação, o adaptador é recusado
 * neles do mesmo jeito, pela classe, quando o bean é criado.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ProviderAdapter {}
