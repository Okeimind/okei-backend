package io.github.okeimind.api.error;

import io.github.okeimind.shared.ErrorResponse;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Responde no caminho de erro do container ({@code /error}), no lugar do controller padrão do
 * Spring Boot. Cobre os erros que não passam pelo {@link ApiExceptionHandler}, como o {@code
 * sendError} e a exceção lançada num filtro, e devolve o mesmo {@link ErrorResponse}.
 *
 * <p>Sem o status que o container grava no despacho de erro, a chamada veio direto do cliente, e a
 * resposta é 404, como a de qualquer caminho sem rota. Status abaixo de 400 também sai 404: o
 * caminho de erro não responde sucesso nem redirecionamento.
 */
@RestController
public class ContainerErrorController implements ErrorController {

  @RequestMapping("${server.error.path:/error}")
  ResponseEntity<ErrorResponse> error(HttpServletRequest request) {
    int status = statusOf(request);
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON)
        .body(ErrorResponses.forStatus(request, status));
  }

  private static int statusOf(HttpServletRequest request) {
    Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
    return status instanceof Integer code && code >= 400 ? code : 404;
  }
}
