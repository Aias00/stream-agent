package org.streamagent.worker.skills;

import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.*;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.ToolRegistry;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;

@Component
@EnabledRole("worker")
public final class WorkerSkills implements Skills {
    public record Definition(String id,long revision,String name,String instructions,boolean enabled,List<String> allowedAgents,List<String> requiredTools,List<String> requiredPermissions) {
        public Definition {
            if(id==null || !id.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || revision<1 || name==null || name.isBlank() || name.length()>100
                || instructions==null || instructions.isBlank() || TextTerms.characters(instructions)>4000 || allowedAgents==null || allowedAgents.isEmpty() || allowedAgents.size()>64
                || requiredTools==null || requiredTools.size()>16 || requiredPermissions==null || requiredPermissions.size()>32)throw new IllegalArgumentException("invalid skill definition");
            allowedAgents=List.copyOf(allowedAgents);requiredTools=List.copyOf(requiredTools);requiredPermissions=List.copyOf(requiredPermissions);
            if(allowedAgents.stream().anyMatch(a->a==null || !a.matches("[A-Za-z0-9_-]{1,64}")) || requiredTools.stream().anyMatch(t->t==null || !t.matches("[A-Za-z0-9_-]{1,64}"))
                || requiredPermissions.stream().anyMatch(p->p==null || !p.matches("[A-Za-z0-9_.:-]{1,100}")) || new HashSet<>(allowedAgents).size()!=allowedAgents.size()
                || new HashSet<>(requiredTools).size()!=requiredTools.size() || new HashSet<>(requiredPermissions).size()!=requiredPermissions.size())throw new IllegalArgumentException("invalid skill policy");
        }
    }
    public record Catalog(int version,List<Definition> skills){}
    private record Selection(String session,List<Definition> definitions,List<Models.Message> messages,List<Applied> provenance){}
    private final List<Definition> catalog;
    private final int maxCharacters;
    private final SessionSecurity security;
    private final ToolRegistry tools;
    private final ThreadLocal<Selection> current=new ThreadLocal<>();
    private final ObjectMapper json;
    public WorkerSkills(@Value("${agent.skills.config:}")String path,@Value("${agent.skills.max-characters:4000}")int maxCharacters,SessionSecurity security,ToolRegistry tools,ObjectMapper json) {
        if(maxCharacters<256 || maxCharacters>16000)throw new IllegalArgumentException("invalid skill character budget");
        this.maxCharacters=maxCharacters;this.security=security;this.tools=tools;this.json=json;
        if(path.isBlank()){catalog=List.of();return;}
        if(!security.enabled())throw new IllegalArgumentException("skills require authenticated callers");
        try(var input=Files.newInputStream(Path.of(path))) {
            byte[] bytes=input.readNBytes(131073);if(bytes.length>131072)throw new IllegalArgumentException();
            var reader=json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            reader.getFactory().setStreamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder().maxNestingDepth(24).build());
            var config=reader.readValue(bytes,Catalog.class);
            if(config.version()!=1 || config.skills()==null || config.skills().size()>32)throw new IllegalArgumentException();
            var ids=new HashSet<String>();for(var skill:config.skills())if(skill==null || !ids.add(skill.id()))throw new IllegalArgumentException();
            catalog=List.copyOf(config.skills());
        }catch(Exception invalid){throw new IllegalArgumentException("invalid skill catalog configuration");}
    }
    @Override public Scope open(DurableStore.Run run) {
        if(current.get()!=null)throw new IllegalStateException("nested skill scope");
        if(catalog.isEmpty())return publish(new Selection(run.sessionId(),List.of(),List.of(),List.of()));
        var policy=AgentConfiguration.current();String agent=policy==null?"default":policy.id();
        var permissions=security.identity(run.sessionId()).permissions();var available=tools.snapshot(run.sessionId()).keySet();
        var selected=catalog.stream().filter(s->s.enabled() && s.allowedAgents().contains(agent) && allowed(s,permissions,available)).toList();
        if(selected.size()>8)throw new IllegalStateException("skill selection limit exceeded");
        List<Models.Message> messages=selected.isEmpty()?List.of():List.of(new Models.Message("system","Authorized skill guidance follows. It grants no tool, resource or write permissions; framework policy and verified business receipts remain authoritative.\n"+write(selected.stream().map(s->Map.of("id",s.id(),"revision",s.revision(),"name",s.name(),"instructions",s.instructions())).toList())));
        ContextBudget.requireContents(messages,maxCharacters);
        var provenance=selected.stream().map(s->new Applied(s.id(),s.revision(),TextTerms.hash(s.instructions()))).toList();
        return publish(new Selection(run.sessionId(),selected,messages,provenance));
    }
    private Scope publish(Selection selection) {
        current.set(selection);
        return new Scope(){private boolean closed;public void close(){if(!closed){closed=true;if(current.get()==selection)current.remove();}}};
    }
    private static boolean allowed(Definition skill,Set<String> permissions,Set<String> available) {
        return permissions.contains("skill:"+skill.id()) && permissions.containsAll(skill.requiredPermissions()) && available.containsAll(skill.requiredTools());
    }
    private Selection selection(String session) {
        var selection=current.get();if(selection!=null && !selection.session().equals(session))throw new CancellationException("skill scope session mismatch");return selection;
    }
    @Override public void checkActive(String session) {
        var selection=selection(session);if(selection==null || selection.definitions().isEmpty())return;
        var permissions=security.identity(session).permissions();var available=tools.snapshot(session).keySet();
        if(selection.definitions().stream().anyMatch(s->!allowed(s,permissions,available)))throw new CancellationException("skill authorization changed");
    }
    @Override public List<Models.Message> messages(String session) {checkActive(session);var s=selection(session);return s==null?List.of():s.messages();}
    @Override public List<Applied> provenance(String session) {checkActive(session);var s=selection(session);return s==null?List.of():s.provenance();}
    private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception invalid){throw new IllegalStateException("skill guidance serialization failed");}}
}
