package io.github.okeimind.api.json;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.util.StreamUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.exc.InvalidDefinitionException;

/**
 * Conversor JSON das requisições HTTP com a leitura do {@link StrictJson}. A escrita das respostas
 * é a do conversor do Spring, com o mesmo {@code JsonMapper}. A mensagem da recusa é fixa e não
 * traz trecho do corpo.
 */
final class StrictJsonHttpMessageConverter extends JacksonJsonHttpMessageConverter {

  private static final Set<String> UNICODE =
      Set.of("UTF-8", "UTF-16", "UTF-16BE", "UTF-16LE", "UTF-32", "UTF-32BE", "UTF-32LE");

  private final StrictJson strict;

  StrictJsonHttpMessageConverter(StrictJson strict) {
    super(strict.mapper());
    this.strict = strict;
  }

  StrictJson strict() {
    return strict;
  }

  @Override
  public Object read(
      ResolvableType type, HttpInputMessage input, @Nullable Map<String, Object> hints)
      throws IOException {
    return read(getJavaType(type.getType(), null), input);
  }

  @Override
  protected Object readInternal(Class<?> clazz, HttpInputMessage input) throws IOException {
    return read(getJavaType((Type) clazz, null), input);
  }

  private Object read(JavaType type, HttpInputMessage input) throws IOException {
    Charset charset = charsetOf(input.getHeaders().getContentType());
    InputStream body = StreamUtils.nonClosing(input.getBody());
    try {
      if (UNICODE.contains(charset.name())) {
        return strict.read(type, body);
      }
      return strict.read(type, new InputStreamReader(body, charset));
    } catch (InvalidDefinitionException error) {
      throw new HttpMessageConversionException("Type definition error", error);
    } catch (JacksonException error) {
      throw new HttpMessageNotReadableException("JSON parse error", error, input);
    }
  }

  private static Charset charsetOf(@Nullable MediaType contentType) {
    if (contentType != null && contentType.getCharset() != null) {
      return contentType.getCharset();
    }
    return StandardCharsets.UTF_8;
  }
}
