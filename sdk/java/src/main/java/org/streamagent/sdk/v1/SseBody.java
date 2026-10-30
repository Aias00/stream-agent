package org.streamagent.sdk.v1;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** One network delivery at a time; its complete frames commit before requesting another delivery. */
public final class SseBody implements HttpResponse.BodySubscriber<Boolean> {
  private final CompletableFuture<Boolean> result = new CompletableFuture<>();
  private final Parser parser;
  private Flow.Subscription subscription;

  public record Limits(int frameBytes, long totalBytes, int frames) {
    public Limits {
      if (frameBytes < 1 || frameBytes > 1024 * 1024 || totalBytes < frameBytes
          || totalBytes > 64L * 1024 * 1024 || frames < 1 || frames > 65536) {
        throw new ProtocolException("INVALID_BUDGET");
      }
    }
    public static Limits defaults() { return new Limits(131072, 8L * 1024 * 1024, 8192); }
  }
  public SseBody(Handler handler) { this(handler, Limits.defaults()); }
  public SseBody(Handler handler, Limits limits) { parser = new Parser(handler, limits); }
  @Override public CompletionStage<Boolean> getBody() { return result; }
  @Override public void onSubscribe(Flow.Subscription value) {
    if (subscription != null || result.isDone()) { value.cancel(); return; }
    subscription = value;
    value.request(1);
  }
  @Override public void onNext(List<ByteBuffer> buffers) {
    if (result.isDone()) return;
    try {
      for (var buffer : buffers) {
        while (buffer.hasRemaining()) {
          if (parser.accept(buffer.get())) {
            // Publish the committed terminal frame before closing transport. Cancellation may
            // otherwise win HttpClient's response future despite successful event processing.
            result.complete(true);
            subscription.cancel();
            return;
          }
        }
      }
      subscription.request(1);
    } catch (Throwable failure) {
      subscription.cancel();
      result.completeExceptionally(failure);
    }
  }
  @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
  @Override public void onComplete() {
    try { parser.finish(); result.complete(false); }
    catch (ProtocolException failure) { result.completeExceptionally(failure); }
  }
  public void cancel() {
    if (subscription != null) subscription.cancel();
    result.cancel(false);
  }

  public interface Handler { boolean accept(Frame frame); }
  public record Frame(String event, String id, String data) {}

  public static final class Parser {
    private final Handler handler;
    private final Limits limits;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder data = new StringBuilder();
    private String event = "message";
    private String id;
    private boolean firstLine = true;
    private boolean previousCr;
    private int frameBytes;
    private long totalBytes;
    private int frames;

    public Parser(Handler handler) { this(handler, Limits.defaults()); }
    public Parser(Handler handler, Limits limits) {
      this.handler = java.util.Objects.requireNonNull(handler);
      this.limits = java.util.Objects.requireNonNull(limits);
    }

    public boolean accept(byte raw) {
      if (++totalBytes > limits.totalBytes() || ++frameBytes > limits.frameBytes()) {
        throw invalid("READ_BUDGET");
      }
      int value = raw & 255;
      if (previousCr) {
        previousCr = false;
        if (value == '\n') return false;
      }
      if (value == '\r' || value == '\n') {
        previousCr = value == '\r';
        return endLine();
      }
      line.write(value);
      return false;
    }

    /** Validate an incomplete UTF-8 suffix, but never dispatch a frame without its final empty line. */
    public void finish() {
      try {
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(line.toByteArray()));
      } catch (CharacterCodingException e) { throw invalid("INVALID_UTF8"); }
    }

    private boolean endLine() {
      String value;
      try {
        value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(line.toByteArray())).toString();
      } catch (CharacterCodingException e) { throw invalid("INVALID_UTF8"); }
      line.reset();
      if (firstLine) {
        firstLine = false;
        if (value.startsWith("\ufeff")) value = value.substring(1);
      }
      if (value.isEmpty()) {
        if (++frames > limits.frames()) throw invalid("READ_BUDGET");
        boolean stop = false;
        if (!data.isEmpty()) {
          data.setLength(data.length() - 1);
          stop = handler.accept(new Frame(event, id, data.toString()));
        }
        event = "message";
        id = null;
        data.setLength(0);
        frameBytes = 0;
        return stop;
      }
      if (value.startsWith(":")) return false;
      int colon = value.indexOf(':');
      String field = colon < 0 ? value : value.substring(0, colon);
      String content = colon < 0 ? "" : value.substring(colon + 1);
      if (content.startsWith(" ")) content = content.substring(1);
      switch (field) {
        case "event" -> event = content;
        case "id" -> {
          if (content.indexOf('\0') >= 0) throw invalid("INVALID_CURSOR");
          id = content;
        }
        case "data" -> data.append(content).append('\n');
        default -> { /* Unknown extension fields and retry never alter durable cursor semantics. */ }
      }
      return false;
    }
  }

  private static ProtocolException invalid(String message) {
    return new ProtocolException(message);
  }
}
