package archfixtures.idempotentpost.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

/**
 * Composta de um nível, com o caminho num alias que não se chama {@code value} nem {@code path}.
 */
@RequestMapping(method = RequestMethod.POST)
@Target({ElementType.METHOD, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface PostRoute {

  @AliasFor(annotation = RequestMapping.class, attribute = "path")
  String[] route() default {};
}
