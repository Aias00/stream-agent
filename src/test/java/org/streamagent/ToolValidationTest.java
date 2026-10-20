package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.streamagent.tools.*;
import static org.junit.jupiter.api.Assertions.*;

class ToolValidationTest {
    final ObjectMapper json=new ObjectMapper();
    @Test void rejectsReferencesDuplicateFieldsAndExcessiveNesting()throws Exception {
        assertThrows(IllegalArgumentException.class,()->new ArgumentsValidator(json.readTree("{\"type\":\"object\",\"properties\":{\"x\":{\"$ref\":\"https://invalid.example/schema\"}}}")));
        var validator=new ArgumentsValidator(json.readTree("{\"type\":\"object\"}"));
        assertThrows(IllegalArgumentException.class,()->validator.parse("{\"x\":1,\"x\":2}"));
        assertThrows(IllegalArgumentException.class,()->validator.parse("{\"x\":"+"[".repeat(30)+"0"+"]".repeat(30)+"}"));
        var pattern=new ArgumentsValidator(json.readTree("{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\",\"pattern\":\"^(a+)+$\"}}}"));
        assertThrows(IllegalArgumentException.class,()->pattern.parse(json.writeValueAsString(java.util.Map.of("value","a".repeat(10000)+"!"))));
    }
    @Test void arithmeticHasNoCodeEvaluationPath() {
        assertEquals("42",Calculator.calculate("6 * (5 + 2)"));assertEquals("0.5",Calculator.calculate("1 / 2"));
        assertThrows(IllegalArgumentException.class,()->Calculator.calculate("__import__('os')"));assertThrows(IllegalArgumentException.class,()->Calculator.calculate("2; rm -rf /"));assertThrows(ArithmeticException.class,()->Calculator.calculate("1 / 0"));
        var disabled=new DockerSandbox(new SandboxSettings(false,"does-not-exist","python:3.12-alpine","",1000,1024,1));
        var failure=assertThrows(ToolFailure.class,()->disabled.execute("print(42)",null));assertEquals("sandbox_disabled",failure.code());
    }
}
