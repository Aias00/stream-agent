package org.streamagent.worker.tools;
import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.Models;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class ToolConversationWindowTest {
    @Test void rollingWindowRetainsInstructionsAndLatestEvidenceWithoutDanglingCalls() {
        var messages=new ArrayList<Models.Message>();messages.add(new Models.Message("system","required original instructions"));messages.add(new Models.Message("user","pinned resource IDs"));
        for(int i=0;i<30;i++){
            messages.add(new Models.Message("assistant","public evidence summary "+i,List.of(new Models.ToolCall("call-"+i,"function",new Models.FunctionCall("resource_diff","{}"))),null));
            messages.add(new Models.Message("tool","observation "+i+"x".repeat(2000),null,"call-"+i));
        }
        var json=new ObjectMapper();ToolConversationWindow.fit(messages,6000,o->{try{return json.writeValueAsString(o);}catch(Exception e){throw new RuntimeException(e);}});
        assertEquals("required original instructions",messages.get(0).content());assertEquals("pinned resource IDs",messages.get(1).content());assertTrue(messages.getLast().content().startsWith("observation 29"));
        var calls=new HashSet<String>();for(var m:messages){if(m.tool_calls()!=null)m.tool_calls().forEach(c->calls.add(c.id()));if("tool".equals(m.role()))assertTrue(calls.remove(m.tool_call_id()));}assertTrue(calls.isEmpty());
    }
}
