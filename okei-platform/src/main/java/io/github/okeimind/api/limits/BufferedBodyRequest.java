package io.github.okeimind.api.limits;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/** Requisição com o corpo já lido pelo filtro do teto, servido da memória. */
final class BufferedBodyRequest extends HttpServletRequestWrapper {

  private final byte[] body;
  private boolean opened;

  BufferedBodyRequest(HttpServletRequest request, byte[] body) {
    super(request);
    this.body = body;
  }

  @Override
  public ServletInputStream getInputStream() {
    if (opened) {
      throw new IllegalStateException("The request body was already opened");
    }
    opened = true;
    return new BodyStream(new ByteArrayInputStream(body));
  }

  @Override
  public BufferedReader getReader() {
    String encoding = getCharacterEncoding();
    Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
    return new BufferedReader(new InputStreamReader(getInputStream(), charset));
  }

  @Override
  public int getContentLength() {
    return body.length;
  }

  @Override
  public long getContentLengthLong() {
    return body.length;
  }

  private static final class BodyStream extends ServletInputStream {

    private final ByteArrayInputStream source;

    private BodyStream(ByteArrayInputStream source) {
      this.source = source;
    }

    @Override
    public int read() {
      return source.read();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      return source.read(buffer, offset, length);
    }

    @Override
    public boolean isFinished() {
      return source.available() == 0;
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setReadListener(ReadListener listener) {
      throw new UnsupportedOperationException("The request body is already in memory");
    }
  }

  /** Lê o corpo até o fim, ou até um byte além do teto. */
  static byte[] readUpTo(ServletInputStream input, long maxBytes) throws IOException {
    ByteArrayOutputStream read = new ByteArrayOutputStream();
    byte[] chunk = new byte[CHUNK];
    long total = 0;
    int count;
    while (total <= maxBytes && (count = input.read(chunk, 0, chunk.length)) != -1) {
      read.write(chunk, 0, count);
      total += count;
    }
    return read.toByteArray();
  }

  /** Tamanho de cada leitura do corpo. */
  static final int CHUNK = 8192;
}
