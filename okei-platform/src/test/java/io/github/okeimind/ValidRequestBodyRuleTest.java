package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.github.okeimind.api.BinaryBody;
import io.github.okeimind.api.limits.BinaryUpload;
import io.github.okeimind.api.limits.BinaryUploads;
import io.github.okeimind.api.limits.RequestBodyLimitFilter;
import io.github.okeimind.api.paging.PageRequest;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import jakarta.validation.Valid;
import jakarta.validation.groups.Default;
import java.io.InputStream;
import java.io.Reader;
import java.lang.annotation.Annotation;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.ReflectionUtils;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.MatrixVariable;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.SessionAttribute;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartResolver;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.util.ContentCachingRequestWrapper;

/**
 * Regra de build: todo corpo lido por método de controller passa pela Bean Validation do grupo
 * padrão. O parâmetro {@code @RequestBody}, {@code @RequestPart} ou {@code @ModelAttribute} leva
 * {@code @Valid} ou {@code @Validated} (direto ou por anotação composta), e o {@code @Validated}
 * com grupos inclui o {@code Default} (ou um grupo que o estende): sem isso o Spring MVC lê o corpo
 * e não aplica as restrições do DTO, e o campo inválido entra calado. O método de rota não lê o
 * corpo por {@code HttpEntity} nem {@code RequestEntity}, que o Spring MVC não valida. Vale para
 * todo controller, em qualquer caminho.
 *
 * <p>Sob a {@code /v1}, o corpo só entra por {@code @RequestBody} de um DTO, lido pelo leitor
 * estrito, que recebe um objeto JSON e o lê campo a campo. O DTO cujo criador do Jackson recebe o
 * corpo inteiro é recusado ({@link JsonBodyTypes}). Ficam de fora {@code InputStream}, {@code
 * Reader}, {@code @RequestBody} de texto, bytes, mapa, lista, {@code JsonNode} ou {@code Object}, o
 * multipart ({@code @RequestPart}, {@code MultipartFile} e {@code Part}), porque o arquivo entra
 * pelo {@link BinaryBody}, e {@code @ModelAttribute}, que ignora parâmetro desconhecido. O
 * parâmetro sem anotação de ligação é um {@code @ModelAttribute} implícito, a não ser que o tipo
 * esteja em {@link #RESOLVED_TYPES}. O {@link BinaryBody} só entra em rota da lista de operações
 * binárias. O {@link RequestBodyRoutesTest} cobra o mesmo das rotas registradas.
 *
 * <p>Também sob a {@code /v1}, o corpo é o último parâmetro ligado à requisição. O Spring MVC lê os
 * argumentos na ordem do método, e o corpo declarado antes seria recusado antes do parâmetro
 * ausente, ao contrário do que o contrato diz. Depois dele só vêm os {@link #AFTER_BODY_TYPES}.
 *
 * <p>O método {@code @ModelAttribute} de um controller, ou de um {@code @ControllerAdvice}, roda
 * antes da rota e recebe os mesmos argumentos. Ele também não recebe o corpo, em caminho nenhum.
 *
 * <p>Só as classes de {@link #BODY_READER_CLASSES} leem o corpo da requisição, pela API do Servlet
 * ou por uma classe do Spring que o lê. A regra vale para toda classe de produção, para o
 * controller não passar a requisição a uma classe de apoio que leia o corpo por ele. As formas que
 * estas duas regras não veem, como os parâmetros de um formulário, são fechadas em execução, pelo
 * tipo do corpo, no {@link RequestBodyLimitFilter}.
 */
class ValidRequestBodyRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.validbody";

  /** Anotações de parâmetro que ligam o corpo, ou parte dele, a um objeto. */
  private static final List<Class<? extends Annotation>> BODY_BINDINGS =
      List.of(RequestBody.class, RequestPart.class, ModelAttribute.class);

  /**
   * Tipos aceitos sem anotação de ligação num método da {@code /v1}: os que o projeto resolve por
   * argumento próprio e os do Servlet. Lista fechada; um tipo novo entra aqui no mesmo commit do
   * resolvedor dele.
   */
  static final Set<Class<?>> RESOLVED_TYPES =
      Set.of(PageRequest.class, HttpServletRequest.class, HttpServletResponse.class);

  /**
   * Tipos que podem vir depois do corpo, porque não recusam a requisição. O {@link PageRequest}
   * fica de fora: ele lê a query string e recusa cursor, filtro e {@code limit} inválidos.
   */
  private static final Set<Class<?>> AFTER_BODY_TYPES =
      Set.of(HttpServletRequest.class, HttpServletResponse.class);

  /** Anotações que dizem de onde vem o valor de um parâmetro que não é corpo. */
  private static final List<Class<? extends Annotation>> VALUE_BINDINGS =
      List.of(
          RequestParam.class,
          PathVariable.class,
          RequestHeader.class,
          CookieValue.class,
          MatrixVariable.class,
          RequestAttribute.class,
          SessionAttribute.class,
          AuthenticationPrincipal.class);

  /** Pacotes de tipos que não são DTO da aplicação. */
  private static final List<String> LIBRARY_PACKAGES =
      List.of(
          "java.", "jakarta.", "tools.jackson.", "com.fasterxml.jackson.", "org.springframework.");

  /**
   * Classes de produção que leem o corpo da requisição: o filtro do teto, a requisição que ele
   * entrega com o corpo já lido, a captura do corpo para a idempotência e o leitor estrito de JSON.
   * Os dois últimos leem pela mensagem do Spring. Lista fechada.
   */
  private static final Set<String> BODY_READER_CLASSES =
      Set.of(
          "io.github.okeimind.api.limits.RequestBodyLimitFilter",
          "io.github.okeimind.api.limits.BufferedBodyRequest",
          "io.github.okeimind.idempotency.internal.RequestBodyCapture",
          "io.github.okeimind.api.json.StrictJsonHttpMessageConverter");

  /** Métodos do {@code HttpServletRequest} que entregam o corpo. */
  private static final Set<String> BODY_READERS =
      Set.of("getInputStream", "getReader", "getPart", "getParts");

  static final String DESCRIPTION =
      "validate every body parameter of a controller method (@RequestBody, @RequestPart,"
          + " @ModelAttribute) with @Valid or @Validated in the default group, read no body through"
          + " HttpEntity and, under /v1, take the body only as a @RequestBody DTO"
          + " declared after every request parameter";

  static final String READS_DESCRIPTION = "not read the request body outside the closed list";

  private static final BinaryUploads PRODUCTION_UPLOADS =
      new BinaryUploads(RequestBodyLimitFilter.BINARY_UPLOADS);

  private static final List<String> PDF = List.of("application/pdf");

  /** Lista de teste, com as rotas de isca que podem receber o {@link BinaryBody}. */
  private static final BinaryUploads BAIT_UPLOADS =
      new BinaryUploads(
          List.of(
              new BinaryUpload("PUT", "/v1/raw/{id}/content", DataSize.ofMegabytes(1), PDF),
              new BinaryUpload("PUT", "/v1/ordered/{id}/binary", DataSize.ofMegabytes(1), PDF)));

  private static JavaClasses production;

  @BeforeAll
  static void importProductionClasses() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .withImportOption(new SealSignerArtifact())
            .importPackages(ROOT);
  }

  static ArchRule requestBodiesAreValidated(String root, BinaryUploads uploads) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and(
            DescribedPredicate.describe(
                "are controllers",
                type ->
                    ControllerMappings.isController(type)
                        || type.isAnnotatedWith(ControllerAdvice.class)
                        || type.isMetaAnnotatedWith(ControllerAdvice.class)))
        .should(
            new ArchCondition<JavaClass>(DESCRIPTION) {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                for (JavaMethod method : controller.getAllMethods()) {
                  boolean handler = ControllerMappings.isHandler(method);
                  boolean v1 = handler && ControllerMappings.underV1(controller, method);
                  boolean listed =
                      handler
                          && ControllerMappings.routes(controller, method).stream()
                              .allMatch(uploads::contains);
                  for (Parameter parameter : method.reflect().getParameters()) {
                    problem(parameter, handler, v1, listed)
                        .map(text -> method.getFullName() + " reads parameter " + text)
                        .ifPresent(text -> events.add(SimpleConditionEvent.violated(method, text)));
                  }
                }
                modelMethodProblems(controller.reflect())
                    .forEach(text -> events.add(SimpleConditionEvent.violated(controller, text)));
              }
            });
  }

  /** Métodos {@code @ModelAttribute} da classe, sem rota, que recebem o corpo da requisição. */
  static List<String> modelMethodProblems(Class<?> type) {
    return Arrays.stream(ReflectionUtils.getAllDeclaredMethods(type))
        .filter(method ->
            AnnotatedElementUtils.hasAnnotation(method, ModelAttribute.class)
                && ControllerMappings.mapping(method) == null)
        .flatMap(method ->
            Arrays.stream(method.getParameters())
                .flatMap(parameter ->
                    asStream(parameter).or(() -> asEntity(parameter)).stream()
                        .map(text ->
                            method.getDeclaringClass().getName()
                                + "."
                                + method.getName()
                                + " runs before the handler and reads parameter "
                                + indexOf(parameter)
                                + " "
                                + text)))
        .sorted()
        .toList();
  }

  static ArchRule onlyListedClassesReadTheRequestBody(String root, Set<String> readers) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(READS_DESCRIPTION) {
              @Override
              public void check(JavaClass type, ConditionEvents events) {
                if (!readers.contains(type.getName())) {
                  bodyReads(type)
                      .forEach(text -> events.add(SimpleConditionEvent.violated(type, text)));
                }
              }
            });
  }

  /** Chamadas e referências de método da classe que leem o corpo da requisição. */
  static List<String> bodyReads(JavaClass type) {
    return Stream.<JavaCodeUnitAccess<?>>concat(
            type.getCodeUnitCallsFromSelf().stream(), type.getCodeUnitReferencesFromSelf().stream())
        .flatMap(access ->
            bodyReader(access).stream()
                .map(reader -> access.getOrigin().getFullName() + " reads the body with " + reader))
        .distinct()
        .sorted()
        .toList();
  }

  /**
   * O que lê o corpo na chamada: a API do Servlet, a mensagem do Spring ou uma classe dele que
   * embrulha a requisição. A resposta de um cliente HTTP não é corpo de requisição.
   */
  private static Optional<String> bodyReader(JavaCodeUnitAccess<?> access) {
    JavaClass owner = access.getTargetOwner();
    String name = access.getTarget().getName();
    if (owner.isAssignableTo(ContentCachingRequestWrapper.class)) {
      return Optional.of("ContentCachingRequestWrapper");
    }
    if (owner.isAssignableTo(ServletRequest.class)) {
      return BODY_READERS.contains(name) ? Optional.of(name + " of the request") : Optional.empty();
    }
    if (name.equals("getBody")
        && owner.isAssignableTo(HttpInputMessage.class)
        && !owner.isAssignableTo(ClientHttpResponse.class)) {
      return Optional.of("getBody of the request");
    }
    return Stream.of(
            Map.entry(HttpMessageConverter.class, "read"),
            Map.entry(ServerRequest.class, "create"),
            Map.entry(MultipartResolver.class, "resolveMultipart"))
        .filter(reader -> owner.isAssignableTo(reader.getKey()) && name.equals(reader.getValue()))
        .map(reader -> reader.getKey().getSimpleName() + "." + reader.getValue())
        .findFirst();
  }

  /**
   * Problema do parâmetro, já com o índice no começo do texto, ou vazio.
   *
   * @param handler o método é de rota
   * @param v1 a rota fica sob a {@code /v1}
   * @param listed a rota está na lista de operações binárias
   */
  static Optional<String> problem(
      Parameter parameter, boolean handler, boolean v1, boolean listed) {
    String position = indexOf(parameter) + " ";
    Class<?> type = parameter.getType();
    if (v1 && asStream(parameter).isPresent()) {
      return asStream(parameter).map(text -> position + text);
    }
    if (handler && BinaryBody.class.isAssignableFrom(type)) {
      return listed
          ? Optional.empty()
          : Optional.of(position + "as BinaryBody in a route outside the list of binary uploads");
    }
    if (v1 && isFile(parameter.getParameterizedType())) {
      return Optional.of(position + "as a multipart file; use BinaryBody");
    }
    if (handler && asEntity(parameter).isPresent()) {
      return asEntity(parameter).map(text -> position + text);
    }
    for (Class<? extends Annotation> binding : BODY_BINDINGS) {
      if (parameter.getAnnotation(binding) == null) {
        continue;
      }
      String name = "@" + binding.getSimpleName();
      Validated validated = AnnotatedElementUtils.findMergedAnnotation(parameter, Validated.class);
      if (validated != null && !includesTheDefaultGroup(validated.value())) {
        return Optional.of(
            position + "with " + name + " validated by groups that leave out the default group");
      }
      if (validated == null && parameter.getAnnotation(Valid.class) == null) {
        return Optional.of(position + "with " + name + " without @Valid or @Validated");
      }
    }
    return v1
        ? problemUnderV1(parameter)
            .or(() -> problemAfterTheBody(parameter))
            .map(text -> position + text)
        : Optional.empty();
  }

  private static Optional<String> asStream(Parameter parameter) {
    Class<?> type = parameter.getType();
    return InputStream.class.isAssignableFrom(type) || Reader.class.isAssignableFrom(type)
        ? Optional.of("as " + type.getSimpleName() + ", which reads the body by hand")
        : Optional.empty();
  }

  private static Optional<String> asEntity(Parameter parameter) {
    Class<?> type = parameter.getType();
    return HttpEntity.class.isAssignableFrom(type)
        ? Optional.of(
            "as "
                + type.getSimpleName()
                + ", which the Spring MVC does not validate; use @Valid @RequestBody")
        : Optional.empty();
  }

  /** O parâmetro vem depois do corpo e pode recusar a requisição. */
  private static Optional<String> problemAfterTheBody(Parameter parameter) {
    boolean afterBody =
        Arrays.stream(parameter.getDeclaringExecutable().getParameters())
            .limit(indexOf(parameter))
            .anyMatch(earlier ->
                earlier.getAnnotation(RequestBody.class) != null
                    || BinaryBody.class.isAssignableFrom(earlier.getType()));
    return afterBody && !AFTER_BODY_TYPES.contains(parameter.getType())
        ? Optional.of("after the body; declare the body last")
        : Optional.empty();
  }

  private static Optional<String> problemUnderV1(Parameter parameter) {
    Class<?> type = parameter.getType();
    if (parameter.getAnnotation(ModelAttribute.class) != null) {
      return Optional.of("with @ModelAttribute, which ignores unknown parameters");
    }
    if (parameter.getAnnotation(RequestBody.class) != null) {
      String body = "with @RequestBody of " + type.getSimpleName();
      if (!isDto(type)) {
        return Optional.of(body + ", which is not a DTO");
      }
      return JsonBodyTypes.readsOnlyFields(type)
          ? Optional.empty()
          : Optional.of(body + ", whose creator takes the whole body");
    }
    if (parameter.getAnnotation(RequestPart.class) != null) {
      return Optional.of("with @RequestPart, a multipart body");
    }
    if (AnnotatedElementUtils.isAnnotated(parameter, RequestParam.class)
        && Map.class.isAssignableFrom(type)) {
      return Optional.of(
          "with @RequestParam of " + type.getSimpleName() + ", which accepts unknown names");
    }
    if (RESOLVED_TYPES.contains(type)
        || VALUE_BINDINGS.stream()
            .anyMatch(binding -> AnnotatedElementUtils.isAnnotated(parameter, binding))) {
      return Optional.empty();
    }
    return Optional.of(
        "of type "
            + type.getSimpleName()
            + " without a binding annotation, an implicit @ModelAttribute");
  }

  /** Arquivo de multipart, sozinho, em vetor ou como argumento de um tipo genérico. */
  private static boolean isFile(Type type) {
    return switch (type) {
      case Class<?> raw when raw.isArray() -> isFile(raw.getComponentType());
      case Class<?> raw ->
          MultipartFile.class.isAssignableFrom(raw) || Part.class.isAssignableFrom(raw);
      case ParameterizedType generic ->
          Arrays.stream(generic.getActualTypeArguments())
              .anyMatch(ValidRequestBodyRuleTest::isFile);
      case WildcardType wildcard ->
          Arrays.stream(wildcard.getUpperBounds()).anyMatch(ValidRequestBodyRuleTest::isFile);
      default -> false;
    };
  }

  /**
   * Objeto da aplicação que o leitor estrito lê campo a campo: um record ou uma classe concreta.
   */
  private static boolean isDto(Class<?> type) {
    return !type.isPrimitive()
        && !type.isArray()
        && !type.isEnum()
        && !Modifier.isAbstract(type.getModifiers())
        && !Map.class.isAssignableFrom(type)
        && !Iterable.class.isAssignableFrom(type)
        && !CharSequence.class.isAssignableFrom(type)
        && LIBRARY_PACKAGES.stream().noneMatch(type.getName()::startsWith);
  }

  /** Sem grupo, o {@code @Validated} usa o {@code Default}. */
  private static boolean includesTheDefaultGroup(Class<?>[] groups) {
    return groups.length == 0
        || Arrays.stream(groups).anyMatch(group -> Default.class.isAssignableFrom(group));
  }

  private static int indexOf(Parameter parameter) {
    Parameter[] all = parameter.getDeclaringExecutable().getParameters();
    for (int index = 0; index < all.length; index++) {
      if (all[index].equals(parameter)) {
        return index;
      }
    }
    throw new IllegalStateException("parameter not found in its own method");
  }

  @Test
  void productionControllersValidateEveryRequestBody() {
    assertThat(production.stream().filter(ControllerMappings::isController)).isNotEmpty();

    requestBodiesAreValidated(ROOT, PRODUCTION_UPLOADS).check(production);
  }

  @Test
  void onlyTheListedProductionClassesReadTheRequestBody() {
    onlyListedClassesReadTheRequestBody(ROOT, BODY_READER_CLASSES).check(production);

    assertThat(
            production.stream().filter(type -> !bodyReads(type).isEmpty()).map(JavaClass::getName))
        .containsExactlyInAnyOrderElementsOf(BODY_READER_CLASSES);
  }

  /** Nenhuma operação do contrato recebe corpo binário ainda. */
  @Test
  void productionHasNoBinaryUpload() {
    assertThat(PRODUCTION_UPLOADS.operations()).isEmpty();
  }

  @Test
  void requestBodyWithoutValidIsRejected() {
    String base = FIXTURES + ".api.";
    String entities = base + "EntityController.";
    String raw = base + "RawBodyController.";
    String multipart = base + "MultipartController.";
    String ordered = base + "BodyOrderController.";
    String whole = base + "WholeBodyController.";
    String draft = base + "DraftController$Draft";
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);

    assertThatThrownBy(() -> requestBodiesAreValidated(FIXTURES, BAIT_UPLOADS).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains("Rule 'classes that reside in a package '" + FIXTURES + "..'")
              .contains("should " + DESCRIPTION + "' was violated (35 times)")
              .contains(
                  base
                      + "DraftController.rename("
                      + base
                      + "DraftController$Draft) reads"
                      + " parameter 0",
                  base + "DraftController.importDraft(",
                  base + "DraftController.batch(java.lang.String, java.util.Map) reads parameter 1",
                  base + "PageController.answer(")
              .contains(
                  entities
                      + "entity(org.springframework.http.HttpEntity) reads parameter 0 as"
                      + " HttpEntity",
                  entities
                      + "requestEntity(org.springframework.http.RequestEntity) reads parameter 0"
                      + " as RequestEntity",
                  entities
                      + "grouped("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @RequestBody validated by groups that leave out the default group",
                  entities
                      + "part("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @RequestPart without @Valid or @Validated",
                  entities
                      + "model("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @ModelAttribute without @Valid or @Validated",
                  entities
                      + "validModel("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @ModelAttribute, which ignores unknown parameters")
              .contains(
                  raw
                      + "stream(java.io.InputStream) reads parameter 0 as InputStream, which reads"
                      + " the body by hand",
                  raw
                      + "reader(java.io.Reader) reads parameter 0 as Reader, which reads the body"
                      + " by hand",
                  raw + "text(java.lang.String) reads parameter 0 with @RequestBody of String,",
                  raw + "bytes([B) reads parameter 0 with @RequestBody of byte[], which is not",
                  raw + "map(java.util.Map) reads parameter 0 with @RequestBody of Map, which is",
                  raw
                      + "tree(tools.jackson.databind.JsonNode) reads parameter 0 with @RequestBody"
                      + " of JsonNode, which is not a DTO",
                  raw
                      + "enumValue("
                      + base
                      + "RawBodyController$Mood) reads parameter 0 with @RequestBody of Mood, which"
                      + " is not a DTO",
                  raw
                      + "abstractType("
                      + base
                      + "RawBodyController$Shape) reads parameter 0 with @RequestBody of Shape,"
                      + " which is not a DTO",
                  raw + "any(java.lang.Object) reads parameter 0 with @RequestBody of Object,",
                  raw
                      + "implicit("
                      + base
                      + "DraftController$Draft) reads parameter 0 of type Draft without a binding"
                      + " annotation, an implicit @ModelAttribute",
                  raw
                      + "upload(java.lang.String, io.github.okeimind.api.BinaryBody) reads parameter 1 as BinaryBody"
                      + " in a route outside the list of binary uploads")
              .contains(
                  entities
                      + "validPart("
                      + base
                      + "DraftController$Draft) reads parameter 0 with @RequestPart, a multipart"
                      + " body",
                  multipart
                      + "file(org.springframework.web.multipart.MultipartFile) reads parameter 0 as"
                      + " a multipart file; use BinaryBody",
                  multipart + "files(java.util.List) reads parameter 0 as a multipart file;",
                  multipart
                      + "array([Lorg.springframework.web.multipart.MultipartFile;) reads parameter 0"
                      + " as a multipart file;",
                  multipart
                      + "part(jakarta.servlet.http.Part) reads parameter 0 as a multipart file;",
                  multipart
                      + "unbound(org.springframework.web.multipart.MultipartFile) reads parameter 0"
                      + " as a multipart file;")
              .contains(
                  ordered
                      + "queryAfter("
                      + draft
                      + ", java.lang.String) reads parameter 1 after the body; declare the body"
                      + " last",
                  ordered
                      + "pathAfter("
                      + draft
                      + ", jakarta.servlet.http.HttpServletRequest, java.lang.String) reads"
                      + " parameter 2 after the body;",
                  ordered
                      + "headerAfter("
                      + draft
                      + ", java.lang.String) reads parameter 1 after the body;",
                  ordered
                      + "pageAfter("
                      + draft
                      + ", io.github.okeimind.api.paging.PageRequest) reads parameter 1 after the"
                      + " body;",
                  ordered
                      + "afterBinary(io.github.okeimind.api.BinaryBody, java.lang.String) reads"
                      + " parameter 1 after the body;")
              .contains(
                  whole
                      + "text("
                      + base
                      + "WholeBodyController$Text) reads parameter 0 with @RequestBody of Text,"
                      + " whose creator takes the whole body",
                  whole
                      + "tree("
                      + base
                      + "WholeBodyController$Tree) reads parameter 0 with @RequestBody of Tree,"
                      + " whose creator takes the whole body",
                  whole
                      + "inferred("
                      + base
                      + "WholeBodyController$Inferred) reads parameter 0 with @RequestBody of"
                      + " Inferred, whose creator takes the whole body")
              .doesNotContain(whole + "named(")
              .doesNotContain(ordered + "bodyLast(")
              .doesNotContain(raw + "listedUpload(")
              .doesNotContain(raw + "page(")
              .doesNotContain(raw + "servlet(")
              .doesNotContain(entities + "groupedWithDefault(")
              .doesNotContain(entities + "extended(")
              .doesNotContain(entities + "composed(")
              .doesNotContain(entities + "describe(")
              .doesNotContain(base + "DraftController.create(")
              .doesNotContain(base + "DraftController.replace(")
              .doesNotContain(base + "DraftController.archive(")
              .doesNotContain(base + "DraftReader");
        });
  }

  @Test
  void bodyReadFromTheRequestIsRejected() {
    String reader = FIXTURES + ".api.RequestReaderController.";
    String request = "(jakarta.servlet.http.HttpServletRequest) reads the body with ";
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);

    assertThatThrownBy(
            () -> onlyListedClassesReadTheRequestBody(FIXTURES, Set.of()).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error ->
            assertThat(error.getMessage())
                .contains("should " + READS_DESCRIPTION + "' was violated (7 times)")
                .contains(
                    reader + "stream" + request + "getInputStream of the request",
                    reader + "text" + request + "getReader of the request",
                    reader + "part" + request + "getPart of the request",
                    reader + "parts" + request + "getParts of the request",
                    FIXTURES
                        + ".api.RequestReaderController$Helper.read"
                        + request
                        + "getInputStream of the request",
                    FIXTURES + ".support.BodyText.of" + request + "getReader of the request",
                    FIXTURES + ".support.BodyText.first" + request + "getBody of the request")
                .doesNotContain("RawBodyController", "ForwardingController"));
  }

  /** As formas de receber o corpo sem um parâmetro de corpo no método da rota. */
  @Test
  void bodyTakenWithoutABodyParameterIsRejected() {
    String root = "archfixtures.unseenbody";
    String base = root + ".api.";
    String controller = base + "UnseenBodyController.";
    String advice = base + "PreloadingAdvice.";
    String before = " runs before the handler and reads parameter 0 as ";
    String unvalidated = ", which the Spring MVC does not validate; use @Valid @RequestBody";
    String request = "(jakarta.servlet.http.HttpServletRequest) reads the body with ";
    JavaClasses fixtures = new ClassFileImporter().importPackages(root);

    assertThat(
            requestBodiesAreValidated(root, BAIT_UPLOADS)
                .evaluate(fixtures)
                .getFailureReport()
                .getDetails())
        .containsExactlyInAnyOrder(
            base
                + "PreloadedStreamController.load"
                + before
                + "InputStream, which reads the body by hand",
            base + "PreloadedEntityController.load" + before + "RequestEntity" + unvalidated,
            advice + "loadReader" + before + "Reader, which reads the body by hand",
            advice + "loadEntity" + before + "HttpEntity" + unvalidated,
            controller
                + "formMap(org.springframework.util.MultiValueMap) reads parameter 0 with"
                + " @RequestParam of MultiValueMap, which accepts unknown names",
            controller
                + "formPlainMap(java.util.Map) reads parameter 0 with @RequestParam of Map, which"
                + " accepts unknown names");
    assertThat(
            onlyListedClassesReadTheRequestBody(root, Set.of())
                .evaluate(fixtures)
                .getFailureReport()
                .getDetails())
        .containsExactlyInAnyOrder(
            advice + "loadRequest" + request + "getInputStream of the request",
            controller + "converter" + request + "HttpMessageConverter.read",
            controller + "serverRequest" + request + "ServerRequest.create",
            controller + "caching" + request + "ContentCachingRequestWrapper",
            controller + "multipart" + request + "MultipartResolver.resolveMultipart");
  }

  /**
   * Controllers de teste com corpo validado cumprem a regra: o do teste de contexto da validação, o
   * da idempotência ({@code @Valid}) e o do kernel ({@code @Validated}).
   */
  @Test
  void testControllersWithValidatedBodiesFollowTheRule() {
    JavaClasses tests =
        new ClassFileImporter()
            .importPackages(ROOT + ".api.validation", ROOT + ".idempotency", ROOT + ".shared");
    assertThat(tests.contain(ROOT + ".api.validation.BeanValidationTestController")).isTrue();
    assertThat(tests.contain(ROOT + ".idempotency.IdempotencyTestController")).isTrue();
    assertThat(tests.contain(ROOT + ".shared.KernelTestController")).isTrue();

    requestBodiesAreValidated(ROOT, PRODUCTION_UPLOADS).check(tests);
  }
}
