package archfixtures.validbody.api;

import org.springframework.web.bind.annotation.RequestBody;

/** Não é controller: o {@code @RequestBody} solto fica fora da regra. */
public class DraftReader {

  public String read(@RequestBody String body) {
    return body;
  }
}
