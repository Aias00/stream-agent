package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.AgentAcl;
import java.nio.file.*;
import java.util.*;

/** Deployment restoration authority, distinct from API-key scopes. Never issues keys or grants. */
@Component
@ConditionalOnProperty(name={"agent.local-execution.enabled","agent.api.enabled",
    "agent.api.work-items-enabled","agent.api.review-business-enabled"},havingValue="true")
public final class ReviewNativePublication {
    static final String CLIENT="repo-triage-development", TENANT="engineering", SUBJECT="repo-triage-bot";
    static final String WORK_KEY="57e545d2-525b-41e4-bf37-d4686e7571b0";
    static final String SCHEDULE_KEY="51117a33-8fb4-4797-9403-eb0f9456c9ec";
    static final String SCOPE="e9aec067e811f9f460186644e02f546c7b4379f01e60923916dc51b3670de687";
    static final Set<String> REPOS=Set.of("apache/shenyu","aias00/stream-agent");
    static final Set<String> ACTIONS=Set.of("COMMENT","APPROVE","REQUEST_CHANGES");
    static final Map<String,String> PERMISSIONS=Map.of("COMMENT","pull_request:comment","APPROVE","pull_request:approve","REQUEST_CHANGES","pull_request:request_changes");
    static final long ACTOR=25810623;
    private final ReviewStore store;
    private final AgentAcl acl;
    private final DeliveryToolCatalog catalog;
    private final boolean enabled;
    private final long after;
    private final String proofHash;

    public ReviewNativePublication(ReviewStore store,AgentAcl acl,DeliveryToolCatalog catalog,
            @Value("${agent.local-execution.publication.enabled:false}") boolean enabled,
            @Value("${agent.local-execution.publication.after:0}") long after,
            @Value("${agent.local-execution.publication.proof-file:}") String file,
            @Value("${agent.local-execution.publication.proof-sha256:}") String hash) {
        this.store=store;this.acl=acl;this.catalog=catalog;this.enabled=enabled;this.after=after;this.proofHash=hash;
        if(enabled) {
            try {
                var path=Path.of(file);
                if(after<1 || !path.isAbsolute() || Files.isSymbolicLink(path) || Files.size(path)>65536
                        || !ApiAccess.hash(Files.readString(path)).equals(hash)) throw new IllegalArgumentException();
                JsonNode proof=store.json.readTree(Files.readString(path));
                validateProof(proof);
            }catch(Exception invalid){throw new IllegalArgumentException("Original publication restoration proof required");}
        }
    }
    static void validateProof(JsonNode p) {
        Set<String> repos=new HashSet<>(),actions=new HashSet<>();
        p.path("repositories").forEach(n->repos.add(n.asText()));p.path("actions").forEach(n->actions.add(n.asText()));
        if(!p.path("original_publish_reviews").asBoolean() || !"auto".equals(p.path("original_profile_publication").asText())
                || !CLIENT.equals(p.path("client_id").asText()) || !TENANT.equals(p.path("business_tenant").asText())
                || !SUBJECT.equals(p.path("business_subject").asText()) || !WORK_KEY.equals(p.path("work_key_id").asText())
                || !SCHEDULE_KEY.equals(p.path("schedule_key_id").asText()) || !SCOPE.equals(p.path("scope_key").asText())
                || !REPOS.equals(repos) || !ACTIONS.equals(actions) || p.path("original_actor_id").asLong()!=ACTOR
                || !"publication-mcp-normal-operation-user-request-20261117-v1".equals(p.path("authorization_request").asText()))
            throw new ApiProblem(403,"REVIEW_ORIGINAL_AUTHORITY_UNPROVEN");
    }
    static void identity(ApiAccess.Principal p,String repo) {
        if(!CLIENT.equals(p.clientId()) || !WORK_KEY.equals(p.keyId()) || !TENANT.equals(p.businessTenant())
                || !SUBJECT.equals(p.businessSubject()) || !SCOPE.equals(ReviewStore.scope(p)) || !REPOS.contains(repo))
            throw new ApiProblem(403,"REVIEW_NATIVE_PUBLICATION_IDENTITY_DENIED");
    }
    public boolean enabled(){return enabled;}
    long after(){return after;}
    String proofHash(){return proofHash;}
    void require(ApiAccess.Principal p,String repo) {
        if(!enabled)throw new ApiProblem(403,"REVIEW_NATIVE_PUBLICATION_DISABLED");
        identity(p,repo);
        // Re-read enabled client, actual unrevoked original key, capability and business identity.
        for(String permission:List.of("work:read","work:write","work:execute","tasks:create","tasks:read","work:report","context:read","context:write","tools:execute"))
            store.access.requireKey(p,permission);
        store.access.requireBusinessCreation(p);
        var config=store.config(p,repo);
        if(!CLIENT.equals(config.get("client_id")) || !TENANT.equals(config.get("business_tenant"))
                || !SUBJECT.equals(config.get("business_subject")) || !"repo.triage".equals(config.get("capability_id"))
                || !"12".equals(config.get("capability_version")))throw new ApiProblem(403,"REVIEW_NATIVE_PUBLICATION_IDENTITY_DENIED");
        store.access.requireGrant(store.access.lockedClient(CLIENT),"repo.triage","12");
        var definition=store.access.definition("repo.triage","12",true);
        if(!"repo-review".equals(definition.agent().id()) || !definition.agent().enabled())throw new ApiProblem(403,"REVIEW_NATIVE_PUBLICATION_AGENT_DENIED");
        var tool=catalog.require("github_review_submit","1");
        if(!tool.operations().containsAll(ACTIONS) || tool.authorization()==null
                || !"repository".equals(tool.authorization().resourceField()) || !"github:repository:".equals(tool.authorization().resourcePrefix())
                || !"event".equals(tool.authorization().operationField()) || !PERMISSIONS.equals(tool.authorization().actions()))throw new ApiProblem(403,"REVIEW_NATIVE_PUBLICATION_CONTRACT_DENIED");
        var permissions=acl.get("repo-review",CLIENT,TENANT).permissions();
        if(permissions.stream().noneMatch(g->g.resource().equals("github:repository:"+repo) && g.actions().containsAll(PERMISSIONS.values())))
            throw new ApiProblem(403,"REVIEW_ORIGINAL_REPOSITORY_ACL_MISSING");
        store.requireJava(p,repo);
    }
    boolean permitted(ApiAccess.Principal p,String repo) {
        if(!enabled)return false;
        try{require(p,repo);return "gated".equals(store.config(p,repo).get("publication"));}
        catch(ApiProblem denied){return false;}
    }
    static void future(Map<String,Object> event,JsonNode snapshot,long after) {
        if(event.get("import_id")!=null || ((Number)event.get("created_at")).longValue()<=after
                || !"GITHUB".equals(event.get("source")) || !"gated".equals(snapshot.path("review_configuration").path("publication").asText()))
            throw new ApiProblem(403,"REVIEW_FROZEN_EVENT_NOT_PUBLISHABLE");
    }
    Map<String,Object> configuration(ApiAccess.Principal p,String repo) {
        identity(p,repo);var c=store.config(p,repo);
        return Map.of("configuration",c,"expected_hash",store.policy(c),"publication_authority",permitted(p,repo),"proof_sha256",proofHash);
    }
    Map<String,Object> configure(ApiAccess.Principal p,String repo,String expected,String publication,String source,String actor) {
        identity(p,repo);
        if(publication==null || source==null || !Set.of("gated","advice_only").contains(publication)
                || !(source.isEmpty() || repo.equals("apache/shenyu") && source.equals("shenyu-source")))
            throw new ApiProblem(403,"REVIEW_RESTORATION_SCOPE_DENIED");
        store.rows("SELECT repository FROM agent_review_repository WHERE scope_key=? AND repository=? FOR UPDATE",SCOPE,repo);
        var c=store.config(p,repo);store.requireJava(p,repo);
        if(!store.policy(c).equals(expected))throw new ApiProblem(409,"REVIEW_CONFIGURATION_CONFLICT");
        if(publication.equals("gated"))require(p,repo);
        if(!source.isEmpty()) {
            String prefix="agent.resources.sources.shenyu-source.";
            if(!env.getProperty("agent.resources.enabled",Boolean.class,false)
                    || !env.getProperty(prefix+"enabled",Boolean.class,false)
                    || !CLIENT.equals(env.getProperty(prefix+"client-id")) || !TENANT.equals(env.getProperty(prefix+"business-tenant"))
                    || !SUBJECT.equals(env.getProperty(prefix+"business-subject")) || !"git".equals(env.getProperty(prefix+"kind"))
                    || !"/private/state/source-cache/shenyu.git".equals(env.getProperty(prefix+"location"))
                    || !Files.isRegularFile(Path.of("/private/state/source-cache/shenyu.git/HEAD"))
                    || !Files.isDirectory(Path.of("/private/state/source-cache/shenyu.git/objects")))
                throw new ApiProblem(403,"REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE");
        }
        store.db.update("UPDATE agent_review_repository SET publication=?,resource_source=? WHERE scope_key=? AND repository=?",publication,source,SCOPE,repo);
        store.audit(p,"ORIGINAL_FUTURE_POLICY_RESTORED",repo,Map.of("actor",actor,"previous_hash",expected,"publication",publication,"resource_source",source,"after",after,"proof_sha256",proofHash,"existing_events_unchanged",true));
        return configuration(p,repo);
    }
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment env;
    void event(ApiAccess.Principal p,Map<String,Object> event) {
        require(p,(String)event.get("repository"));
        future(event,store.parse((String)event.get("snapshot_json")),after);
    }
}
