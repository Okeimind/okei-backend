package archfixtures.unseenbody.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.Reader;
import org.springframework.http.HttpEntity;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/** Iscas: o corpo recebido por um método que vale para todos os controllers. */
@ControllerAdvice
public class PreloadingAdvice {

  @ModelAttribute
  void loadReader(Reader body) {}

  @ModelAttribute
  void loadEntity(HttpEntity<String> body) {}

  @ModelAttribute("first")
  int loadRequest(HttpServletRequest request) throws IOException {
    return request.getInputStream().read();
  }

  /** Controle: não toca no corpo. */
  @ModelAttribute
  void loadMethod(Model model, HttpServletRequest request) {
    model.addAttribute("method", request.getMethod());
  }

  /** Controle: sem a anotação, o Spring não o chama. */
  void helper(Reader body) {}
}
