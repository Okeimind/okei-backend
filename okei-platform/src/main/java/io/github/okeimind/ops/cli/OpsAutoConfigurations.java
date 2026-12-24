package io.github.okeimind.ops.cli;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;

/**
 * Configurações automáticas do perfil {@code ops}, uma lista fechada: banco, transação, contexto de
 * tenant, trilha, operadores e a própria ferramenta. Nada de servidor web, cadeia de segurança da
 * API, fila de jobs, keystore, storage nem TSA. A lista fica em {@code
 * META-INF/spring/io.github.okeimind.ops.cli.OpsAutoConfigurations.imports}, por nome, sem
 * dependência de classe dos pacotes internos dos outros módulos.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ImportAutoConfiguration
@interface OpsAutoConfigurations {}
