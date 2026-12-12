package io.github.okeimind.shared;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marca um adaptador local: a implementação de uma porta que só serve ao desenvolvimento e aos
 * testes, como o KMS em processo ou o sink de e-mail.
 *
 * <p>Todo adaptador local também tem {@code @Profile({"local", "test"})}. O {@link
 * LocalEnvironmentGuard} derruba a inicialização se um bean com esta anotação estiver carregado e
 * {@code okei.environment} não for {@code local} nem {@code test}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface LocalAdapter {}
