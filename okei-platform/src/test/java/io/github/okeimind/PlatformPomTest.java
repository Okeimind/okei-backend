package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** Confere declarações do pom do okei-platform. */
class PlatformPomTest {

  private static Document pom;
  private static XPath xpath;

  @BeforeAll
  static void readPom() throws Exception {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    pom = factory.newDocumentBuilder().parse(module.toAbsolutePath().resolve("pom.xml").toFile());
    xpath = XPathFactory.newInstance().newXPath();
  }

  private static NodeList directDependencies(String groupId, String artifactId) throws Exception {
    return (NodeList)
        xpath.evaluate(
            "/*[local-name()='project']/*[local-name()='dependencies']/*[local-name()='dependency']"
                + "[*[local-name()='groupId']='"
                + groupId
                + "'][*[local-name()='artifactId']='"
                + artifactId
                + "']",
            pom,
            XPathConstants.NODESET);
  }

  private static String child(Node node, String name) throws Exception {
    return xpath.evaluate("*[local-name()='" + name + "']", node).strip();
  }

  /**
   * Os testes que leem YAML não dependem de o starter do Spring Boot trazer o SnakeYAML. A versão é
   * a do BOM, e o escopo não pode ser {@code test}: o Spring Boot precisa dele para ler o {@code
   * application.yml} no jar.
   */
  @Test
  void declaresSnakeYamlDirectlyWithTheManagedVersionAndKeepsItInTheJar() throws Exception {
    NodeList declarations = directDependencies("org.yaml", "snakeyaml");

    assertThat(declarations.getLength()).isOne();
    Node snakeYaml = declarations.item(0);
    assertThat(child(snakeYaml, "version")).isEmpty();
    assertThat(child(snakeYaml, "scope")).isEqualTo("runtime");
  }
}
