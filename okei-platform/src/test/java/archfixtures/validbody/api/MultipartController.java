package archfixtures.validbody.api;

import jakarta.servlet.http.Part;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Iscas: arquivo recebido por multipart, com anotação de ligação ou sem ela. */
@RestController
@RequestMapping("/v1/multipart")
public class MultipartController {

  @PostMapping("/file")
  public String file(@RequestParam("file") MultipartFile file) {
    return "";
  }

  @PostMapping("/files")
  public String files(@RequestParam("files") List<MultipartFile> files) {
    return "";
  }

  @PostMapping("/array")
  public String array(@RequestParam("files") MultipartFile[] files) {
    return "";
  }

  @PostMapping("/part")
  public String part(@Valid @RequestPart("file") Part file) {
    return "";
  }

  @PostMapping("/unbound")
  public String unbound(MultipartFile file) {
    return "";
  }
}
