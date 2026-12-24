package io.github.okeimind.api.json;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.SerializableString;
import tools.jackson.core.TokenStreamContext;
import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.core.util.JsonParserDelegate;

/**
 * Parser do corpo estrito. Confere cada nome de campo no momento em que o lê: nome repetido no
 * mesmo objeto e nome que o tipo do objeto não declara vão para o {@link BodyFields} e são pulados
 * com o valor, sem chegar ao leitor do objeto. Assim os campos saem na ordem do corpo, e a leitura
 * para no primeiro campo além do teto, em vez de guardar o resto do objeto para depois.
 *
 * <p>Os nomes declarados de um objeto chegam pelo {@link #expect}, chamado pelo leitor do objeto na
 * entrada. Objeto sem nomes declarados (mapa) só tem a conferência de nome repetido, e as chaves
 * dele não entram no caminho de nenhum campo.
 */
final class StrictParser extends JsonParserDelegate {

  private final BodyFields fields;
  private final Deque<Frame> objects = new ArrayDeque<>();

  StrictParser(JsonParser parser, BodyFields fields) {
    super(parser);
    this.fields = fields;
  }

  /**
   * Nomes que o objeto em que o parser está declara. Os nomes já lidos antes da chamada, como o do
   * tipo num objeto polimórfico, não são conferidos.
   */
  void expect(Collection<Object> known) {
    Frame frame = objects.peek();
    if (frame == null) {
      return;
    }
    frame.declared = true;
    if (frame.known == null && frame.names.isEmpty()) {
      Set<String> names = new HashSet<>();
      known.forEach(name -> names.add(String.valueOf(name)));
      frame.known = names;
    }
  }

  /**
   * O tipo do objeto declara os nomes dos campos, e eles não são chaves escolhidas pelo cliente.
   */
  boolean declaresNamesOf(TokenStreamContext object) {
    return objects.stream().anyMatch(frame -> frame.context == object && frame.declared);
  }

  @Override
  public JsonToken nextToken() {
    while (true) {
      JsonToken token = delegate.nextToken();
      if (token == JsonToken.START_OBJECT) {
        objects.push(new Frame(delegate.streamReadContext()));
      } else if (token == JsonToken.END_OBJECT) {
        objects.poll();
      } else if (token == JsonToken.PROPERTY_NAME && refused(delegate.currentName())) {
        delegate.nextToken();
        delegate.skipChildren();
        continue;
      }
      return token;
    }
  }

  private boolean refused(String name) {
    Frame frame = objects.peek();
    if (frame == null) {
      return false;
    }
    String reason = null;
    if (!frame.names.add(name)) {
      reason = BodyField.DUPLICATE;
    } else if (frame.known != null && !frame.known.contains(name)) {
      reason = BodyField.UNKNOWN;
    }
    if (reason == null) {
      return false;
    }
    fields.add(this, FieldPaths.namePath(this), reason);
    return true;
  }

  @Override
  public JsonToken nextValue() {
    JsonToken token = nextToken();
    return token == JsonToken.PROPERTY_NAME ? nextToken() : token;
  }

  @Override
  public @Nullable String nextName() {
    return nextToken() == JsonToken.PROPERTY_NAME ? delegate.currentName() : null;
  }

  @Override
  public boolean nextName(SerializableString name) {
    return nextToken() == JsonToken.PROPERTY_NAME && name.getValue().equals(delegate.currentName());
  }

  @Override
  public int nextNameMatch(PropertyNameMatcher matcher) {
    JsonToken token = nextToken();
    if (token == JsonToken.PROPERTY_NAME) {
      return matcher.matchName(delegate.currentName());
    }
    return token == JsonToken.END_OBJECT
        ? PropertyNameMatcher.MATCH_END_OBJECT
        : PropertyNameMatcher.MATCH_ODD_TOKEN;
  }

  @Override
  public JsonParser skipChildren() {
    JsonToken token = delegate.currentToken();
    delegate.skipChildren();
    if (token == JsonToken.START_OBJECT) {
      objects.poll();
    }
    return this;
  }

  /** Objeto em leitura: contexto, nomes já lidos e nomes declarados pelo tipo. */
  private static final class Frame {
    private final TokenStreamContext context;
    private final Set<String> names = new HashSet<>();
    private @Nullable Set<String> known;
    private boolean declared;

    private Frame(TokenStreamContext context) {
      this.context = context;
    }
  }
}
