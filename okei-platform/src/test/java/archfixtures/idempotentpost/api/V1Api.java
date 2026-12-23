package archfixtures.idempotentpost.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Estereótipo de classe com o prefixo {@code /v1} embutido no {@code RequestMapping}. */
@RestController
@RequestMapping("/v1/things")
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface V1Api {}
