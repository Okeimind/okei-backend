package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/**
 * {@code -DskipTests} pula o Surefire e o Failsafe: o pom pai liga {@code skipITs} a {@code
 * skipTests}, e nenhum pom fixa outro valor para os dois.
 */
class SkipTestsBuildTest {

  private static final Path ROOT =
      Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
          .toAbsolutePath()
          .getParent();

  private static final List<String> MODULES =
      List.of("okei-platform", "okei-devtools", "okei-seal-signer", "okei-signer-protocol");

  private static final XPath XPATH = XPathFactory.newInstance().newXPath();

  private static Document parse(Path file) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    return factory.newDocumentBuilder().parse(file.toFile());
  }

  private static List<String> texts(Document pom, String expression) throws Exception {
    NodeList nodes = (NodeList) XPATH.evaluate(expression, pom, XPathConstants.NODESET);
    List<String> values = new ArrayList<>();
    for (int i = 0; i < nodes.getLength(); i++) {
      values.add(nodes.item(i).getTextContent().strip());
    }
    return values;
  }

  private static String property(String name) {
    return "/*[local-name()='project']/*[local-name()='properties']/*[local-name()='" + name + "']";
  }

  /** Elementos {@code skipTests} e {@code skipITs} na configuração de qualquer plugin. */
  private static final String PLUGIN_SKIPS =
      "//*[local-name()='plugin']//*[local-name()='configuration']"
          + "//*[local-name()='skipITs' or local-name()='skipTests' or local-name()='skip']"
          + "[ancestor::*[local-name()='plugin'][1]"
          + "[*[local-name()='artifactId']='maven-failsafe-plugin'"
          + " or *[local-name()='artifactId']='maven-surefire-plugin']]";

  @Test
  void parentPomDerivesSkipItsFromSkipTests() throws Exception {
    Document pom = parse(ROOT.resolve("pom.xml"));

    assertThat(texts(pom, property("skipTests"))).containsExactly("false");
    assertThat(texts(pom, property("skipITs"))).containsExactly("${skipTests}");
    assertThat(texts(pom, PLUGIN_SKIPS)).isEmpty();
  }

  @Test
  void noModuleOverridesTheSkipProperties() throws Exception {
    for (String module : MODULES) {
      Path file = ROOT.resolve(module).resolve("pom.xml");
      if (!file.toFile().isFile()) {
        continue;
      }
      Document pom = parse(file);
      assertThat(texts(pom, property("skipTests"))).as(module).isEmpty();
      assertThat(texts(pom, property("skipITs"))).as(module).isEmpty();
      assertThat(texts(pom, PLUGIN_SKIPS)).as(module).isEmpty();
    }
  }
}
