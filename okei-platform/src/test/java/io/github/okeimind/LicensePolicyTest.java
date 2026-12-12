package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/** Confere a política de licenças e a ligação dela com o perfil license-check do pom pai. */
class LicensePolicyTest {

  private static Document policy;
  private static Document pom;
  private static XPath xpath;

  @BeforeAll
  static void readFiles() throws Exception {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    Path root = module.toAbsolutePath().getParent();
    policy = parse(root.resolve("build/license-policy.xml"));
    pom = parse(root.resolve("pom.xml"));
    xpath = XPathFactory.newInstance().newXPath();
  }

  private static Document parse(Path file) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    return factory.newDocumentBuilder().parse(file.toFile());
  }

  private static List<String> texts(Document document, String expression) throws Exception {
    NodeList nodes = (NodeList) xpath.evaluate(expression, document, XPathConstants.NODESET);
    List<String> values = new ArrayList<>();
    for (int i = 0; i < nodes.getLength(); i++) {
      values.add(nodes.item(i).getTextContent().strip());
    }
    return values;
  }

  private static String licensePluginSetting(String name) throws Exception {
    return xpath
        .evaluate(
            "/*[local-name()='project']/*[local-name()='profiles']/*[local-name()='profile']"
                + "[*[local-name()='id']='license-check']//*[local-name()='plugin']"
                + "[*[local-name()='artifactId']='license-maven-plugin']"
                + "//*[local-name()='configuration']/*[local-name()='"
                + name
                + "']",
            pom)
        .strip();
  }

  @Test
  void acceptsPermissiveAndWeakCopyleftLicenses() throws Exception {
    assertThat(texts(policy, "/license-policy/allowed/license/@id"))
        .containsExactlyInAnyOrder(
            "Apache-2.0",
            "MIT",
            "MIT-0",
            "BSD-2-Clause",
            "BSD-3-Clause",
            "EPL-2.0",
            "MPL-2.0",
            "LGPL-2.1-only",
            "LGPL-2.1-or-later",
            "LGPL-3.0-only",
            "LGPL-3.0-or-later");
  }

  @Test
  void deniesNetworkCopyleftGplWithoutExceptionAndSourceAvailableLicenses() throws Exception {
    assertThat(texts(policy, "/license-policy/denied/license/@id"))
        .containsExactlyInAnyOrder("AGPL-3.0", "GPL-2.0", "GPL-3.0", "SSPL-1.0", "BUSL-1.1");
  }

  @Test
  void eachLicenseNameMapsToASingleIdentifier() throws Exception {
    List<String> names = texts(policy, "/license-policy/*/license/name");

    assertThat(names).doesNotHaveDuplicates();
  }

  @Test
  void licenseCheckProfileFailsOnForbiddenAndMissingLicenses() throws Exception {
    assertThat(licensePluginSetting("failOnBlacklist")).isEqualTo("true");
    assertThat(licensePluginSetting("failOnMissing")).isEqualTo("true");
    assertThat(licensePluginSetting("includedLicenses"))
        .isEqualTo("file:${license-policy.dir}/included.txt");
    assertThat(licensePluginSetting("excludedLicenses"))
        .isEqualTo("file:${license-policy.dir}/excluded.txt");
    assertThat(licensePluginSetting("licenseMergesUrl"))
        .isEqualTo("file:${license-policy.dir}/merges.txt");
  }
}
