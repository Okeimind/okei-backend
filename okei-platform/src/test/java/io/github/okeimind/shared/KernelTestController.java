package io.github.okeimind.shared;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.validation.Errors;
import org.springframework.validation.Validator;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller usado só nos testes do kernel. {@code @TestComponent} o tira da varredura de
 * componentes; cada teste o importa quando precisa.
 */
@TestComponent
@RestController
@RequestMapping("/test/kernel")
class KernelTestController {

  private final Clock clock;

  KernelTestController(Clock clock) {
    this.clock = clock;
  }

  @InitBinder("signersRequest")
  void signersValidator(WebDataBinder binder) {
    binder.addValidators(new SignersValidator());
  }

  @GetMapping("/ok")
  Map<String, @Nullable String> ok() {
    return Collections.singletonMap("mdc_request_id", MDC.get(RequestId.MDC_KEY));
  }

  @PostMapping("/signers")
  Map<String, Integer> signers(@Validated @RequestBody SignersRequest signersRequest) {
    return Map.of("signers", signersRequest.getSigners().size());
  }

  @GetMapping("/search")
  Map<String, Integer> search(@RequestParam("limit") int limit) {
    return Map.of("limit", limit);
  }

  @GetMapping("/conflict")
  void conflict() {
    throw new DomainException(ErrorStatus.CONFLICT, "envelope_not_cancellable", "Não cancelável.");
  }

  @GetMapping("/rate-limited")
  void rateLimited() {
    throw new DomainException(
        ErrorStatus.TOO_MANY_REQUESTS,
        "rate_limited",
        "Limite excedido.",
        List.of(),
        Duration.ofMillis(1_500));
  }

  @GetMapping("/boom")
  void boom() {
    throw new IllegalStateException("unexpected failure in test");
  }

  @GetMapping("/container-error/{status}")
  void containerError(@PathVariable int status, HttpServletResponse response) throws IOException {
    response.sendError(status);
  }

  @GetMapping("/time")
  Times time() {
    return new Times(
        clock.instant(),
        OffsetDateTime.now(clock),
        ZonedDateTime.now(clock),
        Date.from(clock.instant()));
  }

  @GetMapping("/local-time")
  Map<String, LocalDateTime> localTime() {
    return Map.of("at", LocalDateTime.now(clock));
  }

  @GetMapping("/local-time-key")
  Map<LocalDateTime, String> localTimeKey() {
    return Map.of(LocalDateTime.now(clock), "at");
  }

  record Times(Instant instant, OffsetDateTime offset, ZonedDateTime zoned, Date date) {}

  /** Corpo com getters, para o {@link Validator} do Spring navegar por {@code signers[i]}. */
  static class SignersRequest {
    private List<Signer> signers = List.of();

    public List<Signer> getSigners() {
      return signers;
    }

    public void setSigners(List<Signer> signers) {
      this.signers = signers;
    }
  }

  static class Signer {
    private @Nullable String name;
    private @Nullable String email;
    private @Nullable String phone;

    public @Nullable String getName() {
      return name;
    }

    public void setName(@Nullable String name) {
      this.name = name;
    }

    public @Nullable String getEmail() {
      return email;
    }

    public void setEmail(@Nullable String email) {
      this.email = email;
    }

    public @Nullable String getPhone() {
      return phone;
    }

    public void setPhone(@Nullable String phone) {
      this.phone = phone;
    }
  }

  /** Validação de teste: todo signatário precisa de nome e de e-mail ou telefone. */
  static class SignersValidator implements Validator {

    @Override
    public boolean supports(Class<?> type) {
      return SignersRequest.class.isAssignableFrom(type);
    }

    @Override
    public void validate(Object target, Errors errors) {
      List<Signer> signers = ((SignersRequest) target).getSigners();
      if (signers.isEmpty()) {
        errors.rejectValue("signers", "NotEmpty");
      }
      for (int i = 0; i < signers.size(); i++) {
        Signer signer = signers.get(i);
        if (signer.getName() == null || signer.getName().isBlank()) {
          errors.rejectValue("signers[" + i + "].name", "required");
        }
        if (signer.getEmail() == null && signer.getPhone() == null) {
          errors.rejectValue("signers[" + i + "]", "email_or_phone_required");
        }
      }
    }
  }
}
