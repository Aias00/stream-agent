package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.streamagent.domain.access.*;
import java.nio.file.*;
import java.util.*;

/** Restores only original shenyu-source maintenance for future frozen native GitHub events. */
@Component
@ConditionalOnProperty(name={"agent.local-execution.enabled","agent.local-execution.recovery.source-enabled",
    "agent.api.enabled","agent.api.work-items-enabled","agent.api.review-business-enabled"},havingValue="true")
public final class ReviewSourcePreparation {
    private static final Path CACHE=Path.of("/private/state/source-cache/shenyu.git");
    private final ReviewStore store;
    private final ReviewNativePublication publication;
    private final ReviewGitHub github;
    private final Environment env;
    public ReviewSourcePreparation(ReviewStore store,ReviewNativePublication publication,ReviewGitHub github,Environment env) {
        this.store=store;this.publication=publication;this.github=github;this.env=env;
    }
    void requireSource(ApiAccess.Principal p,JsonNode snapshot) {
        String repo=snapshot.path("repository").asText();
        ReviewNativePublication.identity(p,repo);
        if(!repo.equals("apache/shenyu") || !snapshot.path("kind").asText().equals("PR")
                || !snapshot.path("review_configuration").path("resource_source").asText().equals("shenyu-source"))
            throw new ApiProblem(403,"REVIEW_SOURCE_SCOPE_DENIED");
        publication.require(p,repo); // existing original client/key/capability and repository ACL; no grant added
        var c=store.config(p,repo);var frozen=snapshot.path("review_configuration");
        if(!Objects.equals(c.get("resource_source"),"shenyu-source")
                || !frozen.path("capability_id").asText().equals(c.get("capability_id"))
                || !frozen.path("capability_version").asText().equals(c.get("capability_version")))
            throw new ApiProblem(403,"REVIEW_SOURCE_SCOPE_DENIED");
        String prefix="agent.resources.sources.shenyu-source.";
        if(!env.getProperty("agent.resources.enabled",Boolean.class,false)
                || !env.getProperty(prefix+"enabled",Boolean.class,false)
                || !"git".equals(env.getProperty(prefix+"kind"))
                || !CACHE.toString().equals(env.getProperty(prefix+"location"))
                || !p.clientId().equals(env.getProperty(prefix+"client-id"))
                || !p.businessTenant().equals(env.getProperty(prefix+"business-tenant"))
                || !p.businessSubject().equals(env.getProperty(prefix+"business-subject"))
                || !"https://api.github.com".equals(env.getProperty("agent.review.github.origin","https://api.github.com")))
            throw new ApiProblem(403,"REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE");
        var definition=store.access.definition(frozen.path("capability_id").asText(),frozen.path("capability_version").asText(),true);
        if(definition.agentTaskPolicy()==null || !definition.agentTaskPolicy().toolNames().containsAll(
                List.of("resource_list","resource_read","resource_search","resource_diff")))
            throw new ApiProblem(403,"REVIEW_RESOURCE_TOOLS_NOT_AUTHORIZED");
    }
    String prepare(ApiAccess.Principal p,String id,JsonNode snapshot) {
        requireSource(p,snapshot);
        var event=store.owned(p,id);
        long after=env.getProperty("agent.local-execution.recovery.after",Long.class,Long.MAX_VALUE);
        validateEvent(store,event,snapshot,after);
        String base=ReviewStore.sha(snapshot.path("base_sha").asText()),head=ReviewStore.sha(snapshot.path("head_sha").asText());
        var network=network(env);
        var cache=new ReviewSourceCache(CACHE,new ReviewSourceCache.ProcessGit("/private/pr-recovery/git-maintenance.sh",network));
        return cache.prepare(base,head,()->{
            JsonNode compared=github.get(comparePath(base,head));
            return ReviewStore.sha(compared.path("merge_base_commit").path("sha").asText());
        });
    }
    static void validateEvent(ReviewStore store,Map<String,Object> event,JsonNode snapshot,long after) {
        if(after<1 || event.get("import_id")!=null || !Set.of("GITHUB", "WAKEUP", "OPERATOR").contains(event.get("source"))
                || !"apache/shenyu".equals(event.get("repository"))
                || ((Number)event.get("created_at")).longValue()<=after
                || !store.parse((String)event.get("snapshot_json")).equals(snapshot)
                || !Objects.equals(event.get("head_sha"),snapshot.path("head_sha").asText()))
            throw new ApiProblem(409,"REVIEW_FROZEN_SOURCE_NOT_PREPARABLE");
    }
    static Map<String,String> network(Environment env) {
        var network=new HashMap<String,String>();
        for(String key:List.of("HTTPS_PROXY","HTTP_PROXY","NO_PROXY")) {
            String value=env.getProperty(key);if(value!=null)network.put(key,value);
        }
        return Map.copyOf(network);
    }
    static String comparePath(String base,String head) {
        return "/repos/apache/shenyu/compare/"+ReviewStore.sha(base)+"..."+ReviewStore.sha(head)+"?per_page=1";
    }
}
