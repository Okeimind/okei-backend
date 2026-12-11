package io.github.okeimind;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ponto de entrada do okei-platform. O papel do processo vem do perfil ativo: {@code api}, {@code
 * worker}, {@code seal} ou {@code validator}.
 */
@SpringBootApplication
public class OkeiApplication {

  public static void main(String[] args) {
    SpringApplication.run(OkeiApplication.class, args);
  }
}
