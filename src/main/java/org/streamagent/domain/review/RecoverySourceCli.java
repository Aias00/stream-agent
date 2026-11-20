package org.streamagent.domain.review;
import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;

/** Origin-only immutable source maintenance/readiness. Never boots Spring or runs business work. */
public final class RecoverySourceCli {
    static final String BASE="4178629afa3ea2ea3930fb017a462f002b47ed38",HEAD="2f2d0e4dd7b50e305cd34e249f301c4b677f00d0";
    static final Path CACHE=Path.of("/private/state/source-cache/shenyu.git");
    public static void main(String[] args)throws Exception {
        if(args.length!=1 || !Set.of("prepare","verify").contains(args[0]))throw new IllegalArgumentException();
        var j=new ObjectMapper();var env=System.getenv();
        var network=new HashMap<String,String>();for(String k:List.of("HTTPS_PROXY","HTTP_PROXY","NO_PROXY"))if(env.containsKey(k))network.put(k,env.get(k));
        var git=new ReviewSourceCache.ProcessGit("/private/pr-recovery/git-maintenance.sh",network);
        var ready=CACHE.resolve("stream-agent-ready.json");
        if(args[0].equals("prepare")) {
            var gh=new HttpReviewGitHub(j,true,"https://api.github.com",Objects.requireNonNull(env.get("AGENT_REVIEW_GITHUB_TOKEN")));
            String merge=new ReviewSourceCache(CACHE,git).prepare(BASE,HEAD,()->ReviewStore.sha(gh.get(ReviewSourcePreparation.comparePath(BASE,HEAD)).path("merge_base_commit").path("sha").asText()));
            // This metadata does not admit or alter the existing frozen PR8409 event.
            var receipt=Map.of("source_id","shenyu-source","repository","apache/shenyu","base_sha",BASE,"head_sha",HEAD,"comparison_base_sha",merge,"prepared",true);
            Files.writeString(ready,j.writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);
            System.out.println(j.writeValueAsString(receipt));
        }else {
            ReviewSourceCache.safePath(CACHE);
            var receipt=j.readTree(Files.readString(ready));
            if(!receipt.path("base_sha").asText().equals(BASE) || !receipt.path("head_sha").asText().equals(HEAD)
                    || !receipt.path("source_id").asText().equals("shenyu-source") || !receipt.path("repository").asText().equals("apache/shenyu"))throw new IllegalStateException();
            // Verify mode cannot fetch. It fails on every missing commit/tree/blob.
            ReviewSourceCache.Git readOnly=(p,d,a)->{if(a[0].equals("fetch"))throw new IllegalStateException("source incomplete");return git.run(p,d,a);};
            new ReviewSourceCache(CACHE,readOnly).prepare(BASE,HEAD,()->ReviewStore.sha(receipt.path("comparison_base_sha").asText()));
            System.out.println(j.writeValueAsString(receipt));
        }
    }
}
