package io.github.okeimind;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

/**
 * Ponto de entrada do okei-platform. O papel do processo vem do perfil ativo: {@code api}, {@code
 * worker}, {@code seal} ou {@code validator}.
 *
 * <p>A configuração automática do usuário em memória do Spring Security fica de fora: a API
 * autentica por chave, sem {@code UserDetailsService}, sem {@code PasswordEncoder} e sem senha
 * gerada no log.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class OkeiApplication {

  public static void main(String[] args) {
    SpringApplication.run(OkeiApplication.class, args);
  }
}
