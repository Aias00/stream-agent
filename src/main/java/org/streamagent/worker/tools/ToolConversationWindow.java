package org.streamagent.worker.tools;

import org.streamagent.domain.model.Models;
import org.streamagent.domain.context.ContextBudget;
import java.util.*;
import java.util.function.Function;

/** Keeps original instructions, call pairing, recent observations and public notes.
 * Full tool results remain in the durable tool ledger and can be read again via tools. */
final class ToolConversationWindow {
    private ToolConversationWindow(){}
    static void fit(List<Models.Message> messages,int limit,Function<Object,String> encode) {
        try{ContextBudget.requireConversation(encode.apply(messages),limit);return;}catch(ContextBudget.Exceeded full){}
        int lastTool=-1;for(int i=0;i<messages.size();i++)if("assistant".equals(messages.get(i).role()) && messages.get(i).tool_calls()!=null && !messages.get(i).tool_calls().isEmpty())lastTool=i;
        for(int i=0;i<lastTool;i++) {
            var old=messages.get(i);
            if("tool".equals(old.role()))messages.set(i,new Models.Message("tool","{\"archived_observation\":true,\"instruction\":\"Previous full observation is retained in the execution ledger. Re-read the pinned resource if exact evidence is needed; absence here does not mean absent source.\"}",null,old.tool_call_id()));
            else if("assistant".equals(old.role()) && old.tool_calls()!=null && !old.tool_calls().isEmpty())messages.set(i,new Models.Message(old.role(),"",old.tool_calls(),old.tool_call_id()));
            try{ContextBudget.requireConversation(encode.apply(messages),limit);return;}catch(ContextBudget.Exceeded full){}
        }
        // Retire complete old call/result exchanges together, never leave dangling tool IDs.
        while(true) {
            int first=-1,last=-1;
            for(int i=0;i<messages.size();i++)if("assistant".equals(messages.get(i).role()) && messages.get(i).tool_calls()!=null && !messages.get(i).tool_calls().isEmpty()){if(first<0)first=i;last=i;}
            if(first<0 || first==last)break;
            var expected=new HashSet<String>();messages.get(first).tool_calls().forEach(c->expected.add(c.id()));int end=first+1;
            while(end<messages.size() && "tool".equals(messages.get(end).role())){expected.remove(messages.get(end).tool_call_id());end++;}
            if(!expected.isEmpty())break;
            messages.subList(first,end).clear();
            try{ContextBudget.requireConversation(encode.apply(messages),limit);return;}catch(ContextBudget.Exceeded full){}
        }
        ContextBudget.requireConversation(encode.apply(messages),limit);
    }
}
