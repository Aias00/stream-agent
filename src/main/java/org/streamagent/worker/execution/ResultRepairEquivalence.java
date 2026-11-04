package org.streamagent.worker.execution;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.*;

/** Permissive syntax reading is NOT result acceptance. Repairs cannot replace or invent declared facts. */
final class ResultRepairEquivalence {
    private static final ObjectReader READER=new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(JsonReadFeature.ALLOW_TRAILING_COMMA,JsonReadFeature.ALLOW_SINGLE_QUOTES,JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(16000).build()).build())
        .readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static JsonNode read(String candidate) {
        try{if(candidate==null || candidate.length()>16000)return null;JsonNode value=READER.readValue(candidate);return value!=null&&value.isObject()?value:null;}
        catch(Exception invalid){return null;}
    }
    static boolean preserves(JsonNode before,JsonNode after,JsonNode schema) {
        if(before==null || after==null)return false;
        if(before.isObject() && after.isObject()) {
            var properties=schema.path("properties");
            var fields=before.fields();while(fields.hasNext()) {
                var field=fields.next();String key=field.getKey();
                if(!properties.has(key) && schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").booleanValue())continue;
                JsonNode child=properties.has(key)?properties.get(key):schema.path("additionalProperties");
                if(!after.has(key) || !preserves(field.getValue(),after.get(key),child))return false;
            }
            var added=after.fields();while(added.hasNext()) {
                var field=added.next();if(!before.has(field.getKey()) && !field.getValue().equals(properties.path(field.getKey()).get("default")))return false;
            }
            return true;
        }
        if(before.isArray() && after.isArray()) {
            if(before.size()!=after.size())return false;
            for(int i=0;i<before.size();i++)if(!preserves(before.get(i),after.get(i),schema.path("items")))return false;
            return true;
        }
        return before.equals(after);
    }
}
