package archfixtures.idempotentpost.api;

import io.github.okeimind.idempotency.IdempotencyExempt;
import io.github.okeimind.idempotency.Idempotent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** Controller da {@code /v1} com {@code POST} que cumprem e que não cumprem a regra. */
@RestController
@RequestMapping("/v1/envelopes")
public class EnvelopeController {

  @PostMapping
  @Idempotent(resource = "envelope")
  public String create() {
    return "";
  }

  /** Isento listado no teste, com o mesmo motivo. */
  @PostMapping("/preview")
  @IdempotencyExempt(reason = "Calcula a prévia do envelope e não grava nada.")
  public String preview() {
    return "";
  }

  @GetMapping
  public String list() {
    return "";
  }

  @PutMapping("/{id}")
  public String replace() {
    return "";
  }

  /** Isca: {@code POST} com efeito sem a declaração de idempotência. */
  @PostMapping("/{id}/cancel")
  public String cancel() {
    return "";
  }

  /** Isca: o mesmo pelo {@code RequestMapping} com o método. */
  @RequestMapping(path = "/{id}/resend", method = RequestMethod.POST)
  public String resend() {
    return "";
  }

  /** Isca: {@code RequestMapping} sem método aceita {@code POST}. */
  @RequestMapping("/{id}/remind")
  public String remind() {
    return "";
  }

  /** Isca: isenção com o motivo em branco. */
  @PostMapping("/{id}/check")
  @IdempotencyExempt(reason = "  ")
  public String check() {
    return "";
  }

  /** Isca: isenção que não está na lista do teste. */
  @PostMapping("/{id}/estimate")
  @IdempotencyExempt(reason = "Estima o tamanho do envelope sem gravar.")
  public String estimate() {
    return "";
  }

  /** Isca: as duas anotações juntas. */
  @PostMapping("/{id}/copy")
  @Idempotent(resource = "envelope")
  @IdempotencyExempt(reason = "Cópia sem efeito.")
  public String copy() {
    return "";
  }
}
