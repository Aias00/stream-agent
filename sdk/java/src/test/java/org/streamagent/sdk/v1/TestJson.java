package org.streamagent.sdk.v1;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.Map;

final class TestJson implements JsonCodec {
  static final ObjectMapper MAPPER = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  @Override public Map<String, Object> readObject(byte[] value) {
    try { return MAPPER.readValue(value, new TypeReference<>() {}); }
    catch (Exception e) { throw new ProtocolException("INVALID_JSON"); }
  }
  @Override public String write(Object value) {
    try { return MAPPER.writeValueAsString(value); }
    catch (Exception e) { throw new ProtocolException("INVALID_JSON"); }
  }
  @Override public <T> T read(String value, Class<T> type) {
    try { return MAPPER.readValue(value, type); }
    catch (Exception e) { throw new ProtocolException("INVALID_JSON"); }
  }
}
