package archfixtures.servlet;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;

/** Isca: servlet que o contêiner acha pela anotação. */
@WebServlet("/v1/annotated")
public class AnnotatedServlet extends HttpServlet {

  private static final long serialVersionUID = 1L;
}
