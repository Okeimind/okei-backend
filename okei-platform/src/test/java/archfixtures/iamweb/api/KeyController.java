package archfixtures.iamweb.api;

import org.springframework.http.ResponseEntity;

public class KeyController {
  ResponseEntity<String> show() {
    return ResponseEntity.ok("ok");
  }
}
