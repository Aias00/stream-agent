package org.streamagent.domain.access;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import org.junit.jupiter.api.Test;
class TaskRequestDecoderBoundaryTest {
 private final ObjectMapper json=new ObjectMapper();
 private final TaskRequestDecoder decoder=new TaskRequestDecoder(json,Set.of("read_only_tools"));
 @Test void rejectsUnknownWireFieldsAndUnboundedReferences() throws Exception {
  assertThrows(ApiProblem.class,()->decoder.decode(json.readTree("{\"capability_id\":\"a\",\"capability_version\":\"1\",\"input\":{},\"unexpected\":true}"),1));
  var value=json.createObjectNode().put("capability_id","a").put("capability_version","1");value.putObject("input");value.putObject("business_reference").put("a","x".repeat(257));
  assertThrows(ApiProblem.class,()->decoder.decode(value,1));
 }
 @Test void preservesProtocolFeatureAndDeadlineValidation() throws Exception {
  var value=json.createObjectNode().put("capability_id","a").put("capability_version","1");value.putObject("input");value.putArray("required_features").add("read_only_tools");value.put("deadline_seconds",15);
  assertEquals(15,decoder.decode(value,2).deadlineSeconds());
  assertThrows(ApiProblem.class,()->decoder.decode(value,1));
  value.putArray("required_features").add("write_anything");assertThrows(ApiProblem.class,()->decoder.decode(value,2));
 }
 @Test void canonicalizesObjectsRecursivelyWithoutReorderingArrays() throws Exception {
  var a=json.readTree("{\"z\":[{\"b\":2,\"a\":1},3],\"a\":true}");
  assertEquals("{\"a\":true,\"z\":[{\"a\":1,\"b\":2},3]}",decoder.canonical(a).toString());
  assertEquals("z",a.fieldNames().next());
 }
}
