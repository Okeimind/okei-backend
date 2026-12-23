package io.github.okeimind.ops;

import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller usado só no {@link LogPiiScanTest}. Recebe valores sensíveis por caminho, cabeçalho,
 * corpo e parâmetro e os leva aos lugares por onde costumam vazar para o log: MDC, pares chave e
 * valor, mensagem de exceção e mensagem de log com e-mail, telefone, CPF e query string codificada.
 */
@TestComponent
@RestController
class LogScanTestController {

  private static final Logger LOG = LoggerFactory.getLogger(LogScanTestController.class);

  @GetMapping("/s/{token}")
  Map<String, String> openLink(
      @PathVariable String token, @RequestParam(required = false) String fail) {
    MDC.put("link_token", token);
    try {
      LOG.atInfo().addKeyValue("token", token).log("Signing link opened");
      if ("server".equals(fail)) {
        throw new IllegalStateException("Link lookup failed for /s/" + token + " token " + token);
      }
      if ("client".equals(fail)) {
        throw new DomainException(ErrorStatus.NOT_FOUND, "link_not_found", "Link " + token);
      }
      return Map.of("status", "ok");
    } finally {
      MDC.remove("link_token");
    }
  }

  @PostMapping("/test/log-scan/credentials")
  @ResponseStatus(HttpStatus.ACCEPTED)
  void verify(
      @RequestHeader("Authorization") String authorization,
      @RequestBody Map<String, String> body,
      @RequestParam(required = false) String fail) {
    LOG.atInfo()
        .addKeyValue("authorization", authorization)
        .addKeyValue("body", body)
        .log("Credential verification requested");
    LOG.info("Verification code sent to {}", body.get("phone"));
    LOG.info("Copy of the invitation sent to {}", body.get("email"));
    if ("server".equals(fail)) {
      IllegalArgumentException cause =
          new IllegalArgumentException("otp " + body.get("otp") + " secret " + authorization);
      IllegalStateException failure = new IllegalStateException("body " + body, cause);
      failure.addSuppressed(new UnsupportedOperationException(body.get("secret")));
      throw failure;
    }
  }

  @GetMapping("/test/log-scan/otp")
  Map<String, String> checkOtp(
      @RequestParam String code, @RequestParam(defaultValue = "1") int attempt) {
    MDC.put("otp", code);
    try {
      LOG.info("Code checked on attempt {}", attempt);
      return Map.of("status", "ok");
    } finally {
      MDC.remove("otp");
    }
  }

  @PostMapping("/test/log-scan/contacts")
  @ResponseStatus(HttpStatus.ACCEPTED)
  void contacts(@RequestBody Map<String, String> body) {
    String phone = body.get("phone");
    String cpf = body.get("cpf");
    LOG.info(
        "SMS to {} 2026, phone_{}, cpfx{} and {}",
        phone,
        phone.substring(1),
        cpf,
        LogTestData.formattedCpf(cpf));
  }

  /**
   * Exceção concatenada ao texto e também anexada: o {@code toString()} dela traz a mensagem, que
   * aqui é a da causa, com o token e o segredo.
   */
  @GetMapping("/test/log-scan/concatenated")
  Map<String, String> concatenated(@RequestParam String token, @RequestParam String secret) {
    IllegalStateException failure =
        new IllegalStateException(
            new IllegalArgumentException("token " + token + " secret " + secret));
    LOG.error("Lookup failed: " + failure, failure);
    return Map.of("status", "ok");
  }

  /** Corpo lido pelo conversor estrito: só o campo {@code text}. */
  record Note(String text) {}

  /**
   * Corpo estrito: campo desconhecido, nome repetido e tipo errado são recusados antes do método,
   * com o valor carregado de segredo.
   */
  @PostMapping("/test/log-scan/strict")
  @ResponseStatus(HttpStatus.ACCEPTED)
  void strict(@RequestBody Note note) {
    LOG.info("Note received with {} characters", note.text().length());
  }

  /** Corpo com restrições de Bean Validation, recebido por {@code @Valid}. */
  record Checked(@NotBlank String label, @Size(max = 8) String note) {}

  /** Corpo recusado pela validação antes do método, com o valor carregado de segredo. */
  @PostMapping("/test/log-scan/validated")
  @ResponseStatus(HttpStatus.ACCEPTED)
  void validated(@Valid @RequestBody Checked checked) {
    LOG.info("Checked note received with {} characters", checked.note().length());
  }

  /** Telefones e e-mails em formatos raros, cada um numa linha. */
  @PostMapping("/test/log-scan/formats")
  @ResponseStatus(HttpStatus.ACCEPTED)
  void formats(@RequestBody Map<String, String> body) {
    new TreeMap<>(body).forEach((format, value) -> LOG.info("Contact {}: {}", format, value));
  }

  @GetMapping("/test/log-scan/callback")
  Map<String, String> callback(HttpServletRequest request) {
    LOG.info("Callback received {}", request.getQueryString());
    return Map.of("status", "ok");
  }
}
