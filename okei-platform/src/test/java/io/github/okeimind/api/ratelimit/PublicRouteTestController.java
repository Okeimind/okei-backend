package io.github.okeimind.api.ratelimit;

import io.github.okeimind.shared.PublicRouteClass;
import io.github.okeimind.shared.PublicRouteLimit;
import io.github.okeimind.shared.PublicRouteLimitExempt;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Uma rota de teste para cada classe de limite por endereço, uma isenta e uma sem declaração. */
@TestComponent
@RestController
@RequestMapping(PublicRouteTestController.ROOT)
public class PublicRouteTestController {

  public static final String ROOT = "/test/public";
  public static final String TOKEN = ROOT + "/session";
  public static final String SIGN = ROOT + "/sign";
  public static final String BY_CODE = ROOT + "/validate/code-1";
  public static final String BY_FILE = ROOT + "/validate";
  public static final String EXEMPT = ROOT + "/exempt";
  public static final String UNDECLARED = ROOT + "/undeclared";

  /** Chamadas que chegaram a algum método do controller. */
  public static final AtomicInteger CALLS = new AtomicInteger();

  @PublicRouteLimit(PublicRouteClass.TOKEN_AND_OTP)
  @PostMapping("/session")
  String token() {
    return called();
  }

  @PublicRouteLimit(PublicRouteClass.SIGN)
  @PostMapping("/sign")
  String sign() {
    return called();
  }

  @PublicRouteLimit(PublicRouteClass.VALIDATE_BY_CODE)
  @GetMapping("/validate/{code}")
  String byCode(@PathVariable String code) {
    return called();
  }

  @PublicRouteLimit(PublicRouteClass.VALIDATE_BY_FILE)
  @PostMapping("/validate")
  String byFile() {
    return called();
  }

  @PublicRouteLimitExempt(reason = "Não lê nem grava nada.")
  @GetMapping("/exempt")
  String exempt() {
    return called();
  }

  @GetMapping("/undeclared")
  String undeclared() {
    return called();
  }

  private static String called() {
    CALLS.incrementAndGet();
    return "ok";
  }
}
