package io.github.okeimind.ops.cli;

import io.github.okeimind.DatabaseRoleStartupConfiguration;
import io.github.okeimind.shared.SharedConfiguration;
import org.springframework.context.annotation.Import;

/**
 * Fonte do contexto da ferramenta: a lista fechada de {@link OpsAutoConfigurations} e os beans do
 * kernel ({@code Clock}, gerador de UUIDv7 e a recusa de subida sem {@code okei.environment}) e a
 * conferência do papel de conexão. Sem varredura de componentes. A classe não é
 * {@code @Configuration}, e a varredura da aplicação não a registra: fora do {@link OpsTool}, o
 * perfil {@code ops} não sobe.
 */
@OpsAutoConfigurations
@Import({SharedConfiguration.class, DatabaseRoleStartupConfiguration.class})
final class OpsToolApplication {

  private OpsToolApplication() {}
}
