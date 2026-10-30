package org.streamagent.infrastructure.validation;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.core.*;
import com.networknt.schema.*;

/** Local, bounded schema dialect. Never resolves remote or recursive references. */
public final class BoundedJsonSchema {
    private static final String DIALECT="https://json-schema.org/draft/2020-12/schema";
    // The validator bundles the dialect and its vocabulary documents. Permit only
    // classpath loading, then stop before the library's default URI loader.
    private static final JsonSchemaFactory FACTORY=JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012,builder->builder.schemaLoaders(loaders->loaders.values(values->{
        values.clear();values.add(new com.networknt.schema.resource.ClasspathSchemaLoader());values.add(com.networknt.schema.resource.DisallowSchemaLoader.getInstance());
    })));
    private static final JsonSchema META_SCHEMA=FACTORY.getSchema(SchemaLocation.of(DIALECT),configuration());
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(24).maxStringLength(65536).build()).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JsonSchema schema;
    public BoundedJsonSchema(JsonNode definition) {
        if(definition==null || !definition.isObject() || !definition.path("type").asText().equals("object") || definition.toString().length()>16000)throw new IllegalArgumentException("bounded object schema required");
        if(!definition.findValues("$ref").isEmpty() || !definition.findValues("$dynamicRef").isEmpty() || !definition.findValues("$recursiveRef").isEmpty())throw new IllegalArgumentException("schema references unsupported");
        if(definition.has("$schema") && !definition.path("$schema").asText().equals(DIALECT))throw new IllegalArgumentException("unsupported schema dialect");
        depth(definition,0);
        try {
            if(!META_SCHEMA.validate(definition).isEmpty())throw new IllegalArgumentException("invalid JSON schema");
            schema=FACTORY.getSchema(definition,configuration());
            // Some nested validators initialize lazily. Reject invalid RE2 patterns
            // at publication rather than on the first business task.
            schema.initializeValidators();
        }catch(JsonSchemaException | com.google.re2j.PatternSyntaxException invalid){throw new IllegalArgumentException("invalid JSON schema");}
    }
    private static SchemaValidatorsConfig configuration() {
        var config=new SchemaValidatorsConfig();
        config.setRegularExpressionFactory(pattern->{var compiled=com.google.re2j.Pattern.compile(pattern);return value->compiled.matcher(value).find();});
        return config;
    }
    public JsonNode parse(String text,int maxBytes) {
        var value=parseObject(text,maxBytes);
        if(!schema.validate(value).isEmpty())throw new IllegalArgumentException("schema mismatch");return value;
    }
    /** Bound untrusted input before canonicalization, independently of capability availability. */
    public static JsonNode parseObject(String text,int maxBytes) {
        if(text==null || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>maxBytes)throw new IllegalArgumentException("JSON size exceeded");
        try{var value=JSON.readTree(text);if(value==null || !value.isObject())throw new IllegalArgumentException("object required");depth(value,0);return value;
        }catch(java.io.IOException invalid){throw new IllegalArgumentException("invalid JSON");}
    }
    private static void depth(JsonNode node,int level){if(level>24)throw new IllegalArgumentException("JSON depth exceeded");for(var child:node)depth(child,level+1);}
}
