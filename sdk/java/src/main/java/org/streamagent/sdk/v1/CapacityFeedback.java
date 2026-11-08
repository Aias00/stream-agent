package org.streamagent.sdk.v1;
import java.net.http.HttpResponse;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/** Sanitized retry advice. The caller retains the original idempotency key and request. */
public record CapacityFeedback(boolean retryable,Duration retryAfter,String reason) {
  public static CapacityFeedback read(HttpResponse<byte[]> response,JsonCodec codec) {
    boolean retryable=java.util.Set.of(429,502,503,504).contains(response.statusCode());
    String header=response.headers().firstValue("Retry-After").orElse(null),reason=null;
    long seconds=1;
    if(header!=null)try {seconds=header.matches("[0-9]+")?(header.length()>18?3600:Long.parseLong(header)):Duration.between(Instant.now(),ZonedDateTime.parse(header,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).getSeconds();}catch(RuntimeException ignored){}
    byte[] bytes=response.body();
    if(bytes!=null && bytes.length<=8192)try {
      Map<String,Object> value=codec.readObject(bytes);
      if(Boolean.FALSE.equals(value.get("retryable")))retryable=false;
      if(value.get("code") instanceof String code && code.matches("[A-Z_]{1,100}"))reason=code;
      Object delay=value.get("retry_after_seconds");
      if(header==null && (delay instanceof Integer || delay instanceof Long) && ((Number)delay).longValue()>=0)seconds=((Number)delay).longValue();
    }catch(RuntimeException ignored){}
    return new CapacityFeedback(retryable,Duration.ofSeconds(Math.max(0,Math.min(3600,seconds))),reason);
  }
}
