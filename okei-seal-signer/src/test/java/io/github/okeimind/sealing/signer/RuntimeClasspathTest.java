package io.github.okeimind.sealing.signer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * O seal-signer guarda a chave de selo e não pode carregar parser de PDF. O teste lê o classpath de
 * runtime que o maven-dependency-plugin grava em {@code target/runtime-classpath.txt}, soma as
 * classes do próprio módulo e falha se achar alguma classe do PDFBox, do DSS PAdES ou do {@code
 * okei-devtools}, que emite certificados de teste.
 */
class RuntimeClasspathTest {

  private static final List<String> FORBIDDEN_PACKAGES =
      List.of("org/apache/pdfbox/", "eu/europa/esig/dss/pades/", "io/github/okeimind/devtools/");

  @Test
  void runtimeClasspathHasNoPdfboxDssPadesNorDevtoolsClass() throws IOException {
    List<Path> entries = runtimeClasspath();

    assertEquals(List.of(), forbiddenClasses(entries));
  }

  @Test
  void findsForbiddenClassesInJarsAndDirectories(@TempDir Path temp) throws IOException {
    Path jar = temp.resolve("parser.jar");
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
      for (String name :
          List.of(
              "org/apache/pdfbox/Loader.class",
              "META-INF/versions/21/eu/europa/esig/dss/pades/PAdESService.class",
              "io/github/okeimind/devtools/TestPkiGenerator.class",
              "org/apache/pdfbox/resources/glyphlist.txt",
              "org/example/Allowed.class")) {
        zip.putNextEntry(new ZipEntry(name));
        zip.closeEntry();
      }
    }
    Path classes = temp.resolve("classes");
    Path pdfboxClass = classes.resolve("org/apache/pdfbox/pdmodel/PDDocument.class");
    Files.createDirectories(pdfboxClass.getParent());
    Files.write(pdfboxClass, new byte[0]);
    Path allowedClass = classes.resolve("org/example/Other.class");
    Files.createDirectories(allowedClass.getParent());
    Files.write(allowedClass, new byte[0]);

    assertEquals(
        List.of(
            jar + "!org/apache/pdfbox/Loader.class",
            jar + "!META-INF/versions/21/eu/europa/esig/dss/pades/PAdESService.class",
            jar + "!io/github/okeimind/devtools/TestPkiGenerator.class",
            classes + "!org/apache/pdfbox/pdmodel/PDDocument.class"),
        forbiddenClasses(List.of(jar, classes, temp.resolve("missing.jar"))));
  }

  private static List<Path> runtimeClasspath() throws IOException {
    String file = System.getProperty("okei.runtime-classpath-file");
    String output = System.getProperty("okei.output-directory");
    assertNotNull(file, "Rode pelo Maven: falta a propriedade okei.runtime-classpath-file.");
    assertNotNull(output, "Rode pelo Maven: falta a propriedade okei.output-directory.");
    List<Path> entries = new ArrayList<>();
    entries.add(Path.of(output));
    Arrays.stream(Files.readString(Path.of(file)).strip().split(File.pathSeparator))
        .filter(entry -> !entry.isBlank())
        .map(Path::of)
        .forEach(entries::add);
    assertFalse(entries.size() < 2, "O classpath de runtime gravado pelo Maven está vazio.");
    return entries;
  }

  static List<String> forbiddenClasses(List<Path> entries) throws IOException {
    List<String> found = new ArrayList<>();
    for (Path entry : entries) {
      if (Files.isDirectory(entry)) {
        try (Stream<Path> files = Files.walk(entry)) {
          files
              .filter(Files::isRegularFile)
              .map(path -> entry.relativize(path).toString().replace(File.separatorChar, '/'))
              .filter(RuntimeClasspathTest::isForbiddenClass)
              .sorted()
              .forEach(name -> found.add(entry + "!" + name));
        }
      } else if (Files.isRegularFile(entry)) {
        try (JarFile jar = new JarFile(entry.toFile())) {
          jar.stream()
              .map(ZipEntry::getName)
              .filter(RuntimeClasspathTest::isForbiddenClass)
              .forEach(name -> found.add(entry + "!" + name));
        }
      }
    }
    return found;
  }

  private static boolean isForbiddenClass(String name) {
    String unversioned = name.replaceFirst("^META-INF/versions/\\d+/", "");
    return unversioned.endsWith(".class")
        && FORBIDDEN_PACKAGES.stream().anyMatch(unversioned::startsWith);
  }
}
