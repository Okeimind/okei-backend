package io.github.okeimind;

import static io.github.okeimind.WorkflowFiles.ROOT;
import static org.assertj.core.api.Assertions.assertThat;

import archfixtures.testservers.BuilderWithoutAddress;
import archfixtures.testservers.OpenSockets;
import archfixtures.testservers.PlainContainers;
import archfixtures.testservers.RandomPortWithoutAddress;
import io.github.okeimind.testing.LoopbackContainer;
import io.github.okeimind.testing.LoopbackPorts;
import io.github.okeimind.testing.LoopbackPostgres;
import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.constant.ClassDesc;
import java.net.URISyntaxException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Todo servidor que os testes sobem escuta só em {@code 127.0.0.1}. Em todas as interfaces, o macOS
 * aceita a porta que outro programa já ocupa em {@code 127.0.0.1}, e a requisição a {@code
 * localhost} vai para ele.
 *
 * <p>São três jeitos de subir um servidor: o {@code @SpringBootTest} com servidor de verdade, a
 * aplicação montada no código com {@code server.port}, e o soquete aberto sem endereço. Os dois
 * primeiros são lidos do bytecode, com as constantes já resolvidas, e o endereço precisa estar na
 * mesma anotação ou no mesmo método da porta. O contêiner tem a sua própria conferência, porque o
 * endereço dele não é escrito em cada teste.
 *
 * <p>Fica de fora a aplicação com servidor web montada no código sem {@code server.port}, que
 * abriria a porta padrão em todas as interfaces.
 */
class TestServerAddressRuleTest {

  private static final ClassDesc SPRING_BOOT_TEST = ClassDesc.of(SpringBootTest.class.getName());
  private static final Set<String> REAL_SERVER = Set.of("RANDOM_PORT", "DEFINED_PORT");

  private static final Pattern PORT = Pattern.compile("(?:--)?server\\.port(?:=.*)?");
  private static final Pattern ADDRESS = Pattern.compile("(?:--)?server\\.address=127\\.0\\.0\\.1");

  private static final Pattern CONTAINER = Pattern.compile("org\\.testcontainers\\..*Container");

  /** Um argumento, que pode ter dentro uma chamada sem outra chamada dentro dela. */
  private static final String ARGUMENT = "(?:[^,()]|\\([^()]*\\))++";

  /** Sem o endereço, o soquete escuta em todas as interfaces. */
  private static final Pattern OPEN_SOCKET =
      Pattern.compile(
          "(?:new (?:java\\.net\\.)?ServerSocket|\\.createServerSocket)"
              + "\\(ARGUMENT(?:,ARGUMENT)?\\)".replace("ARGUMENT", ARGUMENT)
              + "|new (?:java\\.net\\.)?InetSocketAddress\\(ARGUMENT\\)"
                  .replace("ARGUMENT", ARGUMENT));

  @Test
  void everySpringTestWithARealServerListensOnlyOnLoopback() throws Exception {
    List<ClassModel> classes = testClasses("io/github/okeimind");

    assertThat(classes.stream().filter(type -> realServer(type) != null))
        .as("controle: a leitura das anotações acha os testes")
        .hasSizeGreaterThan(20);
    assertThat(classes.stream().flatMap(type -> annotationWithoutAddress(type).stream())).isEmpty();
  }

  @Test
  void everyApplicationStartedByCodeListensOnlyOnLoopback() throws Exception {
    List<ClassModel> classes = testClasses("io/github/okeimind");

    assertThat(
            classes.stream()
                .flatMap(type -> type.methods().stream())
                .filter(method -> count(strings(method), PORT) > 0))
        .as("controle: a leitura dos métodos acha as aplicações")
        .hasSizeGreaterThan(5);
    assertThat(classes.stream().flatMap(type -> methodsWithoutAddress(type).stream())).isEmpty();
  }

  @Test
  void noTestOpensASocketOnEveryInterface() throws IOException {
    List<String> modules = new ArrayList<>();
    List<String> open = new ArrayList<>();
    try (DirectoryStream<Path> found = Files.newDirectoryStream(ROOT, "okei-*")) {
      for (Path module : found) {
        Path sources = module.resolve("src/test/java/io");
        if (Files.isDirectory(sources)) {
          modules.add(module.getFileName().toString());
          for (Path file : javaFiles(sources)) {
            openSockets(file).forEach(call -> open.add(ROOT.relativize(file) + ": " + call));
          }
        }
      }
    }

    assertThat(modules)
        .as("controle: a leitura passa pelos módulos que abrem soquete em teste")
        .contains("okei-devtools", "okei-platform", "okei-seal-signer");
    assertThat(open).isEmpty();
  }

  /**
   * O endereço do contêiner vem do {@link LoopbackPorts}, que vale para todos. Estas duas classes
   * dão a ele a nova tentativa quando a porta foi tomada.
   */
  @Test
  void everyContainerIsOneOfThoseThatTryAnotherPort() throws Exception {
    List<ClassModel> classes = testClasses("io/github/okeimind");

    assertThat(classes.stream().flatMap(type -> plainContainers(type).stream()))
        .containsExactlyInAnyOrder(
            LoopbackContainer.class.getName() + " extends " + GenericContainer.class.getName(),
            LoopbackPostgres.class.getName() + " extends " + PostgreSQLContainer.class.getName());
  }

  @Test
  void eachWayOfStartingAServerWithoutTheAddressIsReported() throws Exception {
    assertThat(plainContainers(read(PlainContainers.class)))
        .containsExactly(
            PlainContainers.class.getName() + " creates " + PostgreSQLContainer.class.getName());
    assertThat(plainContainers(read(PlainContainers.Extended.class)))
        .containsExactly(
            PlainContainers.Extended.class.getName()
                + " extends "
                + GenericContainer.class.getName());
    assertThat(annotationWithoutAddress(read(RandomPortWithoutAddress.class)))
        .containsExactly("archfixtures.testservers.RandomPortWithoutAddress");
    assertThat(methodsWithoutAddress(read(BuilderWithoutAddress.class)))
        .containsExactly(
            "archfixtures.testservers.BuilderWithoutAddress.argument",
            "archfixtures.testservers.BuilderWithoutAddress.property",
            "archfixtures.testservers.BuilderWithoutAddress.map",
            "archfixtures.testservers.BuilderWithoutAddress.onlyOneOfTwo");
    assertThat(
            openSockets(
                ROOT.resolve(
                    "okei-platform/src/test/java/"
                        + OpenSockets.class.getName().replace('.', '/')
                        + ".java")))
        .containsExactly(
            "new ServerSocket(0)",
            "new ServerSocket(0, 50)",
            ".createServerSocket(0)",
            "new InetSocketAddress(0)",
            "new java.net.ServerSocket(0)",
            "new java.net.InetSocketAddress(0)",
            "new ServerSocket(taken.getLocalPort())");
  }

  private static List<String> annotationWithoutAddress(ClassModel type) {
    Annotation annotation = realServer(type);
    if (annotation == null) {
      return List.of();
    }
    List<String> properties =
        annotation.elements().stream()
            .filter(element -> Set.of("value", "properties").contains(name(element)))
            .flatMap(element -> strings(element.value()).stream())
            .toList();
    return count(properties, ADDRESS) > 0 ? List.of() : List.of(name(type));
  }

  /** A anotação {@code @SpringBootTest} da própria classe, quando ela sobe um servidor. */
  private static Annotation realServer(ClassModel type) {
    return type.findAttribute(Attributes.runtimeVisibleAnnotations())
        .flatMap(found ->
            found.annotations().stream()
                .filter(annotation -> annotation.classSymbol().equals(SPRING_BOOT_TEST))
                .findFirst())
        .filter(annotation ->
            annotation.elements().stream()
                .anyMatch(element ->
                    element.value() instanceof AnnotationValue.OfEnum value
                        && REAL_SERVER.contains(value.constantName().stringValue())))
        .orElse(null);
  }

  private static List<String> methodsWithoutAddress(ClassModel type) {
    return type.methods().stream()
        .filter(method -> {
          List<String> strings = strings(method);
          long addresses = count(strings, ADDRESS);
          if (strings.contains("server.address") && strings.contains("127.0.0.1")) {
            addresses++;
          }
          return addresses < count(strings, PORT);
        })
        .map(method -> name(type) + "." + method.methodName().stringValue())
        .toList();
  }

  /** Contêineres do Testcontainers que a classe cria ou estende direto. */
  private static List<String> plainContainers(ClassModel type) {
    List<String> found = new ArrayList<>();
    type.superclass()
        .map(parent -> parent.asInternalName().replace('/', '.'))
        .filter(parent -> CONTAINER.matcher(parent).matches())
        .ifPresent(parent -> found.add(name(type) + " extends " + parent));
    for (MethodModel method : type.methods()) {
      method
          .code()
          .ifPresent((CodeModel code) ->
              code.forEach(element -> {
                if (element instanceof NewObjectInstruction created) {
                  String container = created.className().asInternalName().replace('/', '.');
                  if (CONTAINER.matcher(container).matches()) {
                    found.add(name(type) + " creates " + container);
                  }
                }
              }));
    }
    return found;
  }

  private static List<String> strings(MethodModel method) {
    List<String> found = new ArrayList<>();
    method
        .code()
        .ifPresent((CodeModel code) ->
            code.forEach(element -> {
              if (element instanceof ConstantInstruction constant
                  && constant.constantValue() instanceof String text) {
                found.add(text);
              }
              if (element instanceof InvokeDynamicInstruction call) {
                call.bootstrapArgs().stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .forEach(found::add);
              }
            }));
    return found;
  }

  private static List<String> strings(AnnotationValue value) {
    return switch (value) {
      case AnnotationValue.OfString text -> List.of(text.stringValue());
      case AnnotationValue.OfArray array ->
          array.values().stream().flatMap(item -> strings(item).stream()).toList();
      default -> List.of();
    };
  }

  private static long count(List<String> strings, Pattern pattern) {
    return strings.stream().filter(text -> pattern.matcher(text).matches()).count();
  }

  /** Os fontes da pasta, menos este, que traz as chamadas das iscas como texto. */
  private static List<Path> javaFiles(Path sources) throws IOException {
    String own = TestServerAddressRuleTest.class.getSimpleName() + ".java";
    try (Stream<Path> files = Files.walk(sources)) {
      return files
          .filter(path -> path.toString().endsWith(".java") && !path.endsWith(own))
          .toList();
    }
  }

  private static List<String> openSockets(Path source) throws IOException {
    Matcher call = OPEN_SOCKET.matcher(Files.readString(source));
    return call.results().map(found -> found.group()).toList();
  }

  private static String name(AnnotationElement element) {
    return element.name().stringValue();
  }

  private static String name(ClassModel type) {
    return type.thisClass().asInternalName().replace('/', '.');
  }

  private static ClassModel read(Class<?> type) throws Exception {
    return ClassFile.of()
        .parse(compiledTests().resolve(type.getName().replace('.', '/') + ".class"));
  }

  private static List<ClassModel> testClasses(String root) throws Exception {
    List<ClassModel> classes = new ArrayList<>();
    try (Stream<Path> files = Files.walk(compiledTests().resolve(root))) {
      for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
        classes.add(ClassFile.of().parse(file));
      }
    }
    return classes;
  }

  private static Path compiledTests() throws URISyntaxException {
    return Path.of(
        TestServerAddressRuleTest.class
            .getProtectionDomain()
            .getCodeSource()
            .getLocation()
            .toURI());
  }
}
