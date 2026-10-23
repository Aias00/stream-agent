package org.streamagent.domain.context;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.util.*;

/** Bounded, session-scoped BM25 implementation; Retriever is replaceable by a vector backend. */
@Service
public class KnowledgeService implements Retriever {
    public static final int MAX_DOCUMENTS=32,MAX_CHUNKS=1024,MAX_DOCUMENT_CHARACTERS=64000;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.SharedKnowledge sharedKnowledge;
    public KnowledgeService(JdbcTemplate db,DurableStore store,ObjectMapper json){this.db=db;this.store=store;this.json=json;}
    public Map<String,Object> ingest(String session,String title,String source,String content) {
        if(title==null || title.isBlank() || title.length()>256 || source==null || source.length()>512 || content==null || content.isBlank() || TextTerms.characters(content)>MAX_DOCUMENT_CHARACTERS)throw new IllegalArgumentException("invalid document");
        String fingerprint=TextTerms.hash(store.json(List.of(title,source,content)));
        return store.sessionTransaction(session,()-> {
            var existing=db.query("SELECT document_id,title,source,created_at FROM agent_document WHERE session_id=? AND fingerprint=?",(r,i)->document(r),session,fingerprint);
            if(!existing.isEmpty())return existing.getFirst();
            int documents=db.queryForObject("SELECT COUNT(*) FROM agent_document WHERE session_id=?",Integer.class,session);
            int chunks=db.queryForObject("SELECT COUNT(*) FROM agent_chunk WHERE session_id=?",Integer.class,session);
            var bodies=split(content,700,80);
            if(documents>=MAX_DOCUMENTS || chunks+bodies.size()>MAX_CHUNKS)throw new IllegalArgumentException("knowledge quota exceeded");
            String document=UUID.randomUUID().toString();long at=store.now();
            db.update("INSERT INTO agent_document(document_id,session_id,fingerprint,title,source,created_at) VALUES(?,?,?,?,?,?)",document,session,fingerprint,title,source,at);
            var batch=new ArrayList<Object[]>();int ordinal=0;
            for(String body:bodies){var terms=TextTerms.frequencies(body);batch.add(new Object[]{UUID.randomUUID().toString(),document,session,ordinal++,body,store.json(terms),terms.values().stream().mapToInt(Integer::intValue).sum()});}
            db.batchUpdate("INSERT INTO agent_chunk(chunk_id,document_id,session_id,ordinal,body,term_frequencies,token_count) VALUES(?,?,?,?,?,?,?)",batch);
            return Map.of("document_id",document,"title",title,"source",source,"created_at",at);
        });
    }
    public static List<String> split(String text,int size,int overlap) {
        var chunks=new ArrayList<String>();int[] points=text.codePoints().toArray();
        for(int start=0;start<points.length;start+=size-overlap){chunks.add(new String(points,start,Math.min(size,points.length-start)));if(start+size>=points.length)break;}
        return chunks;
    }
    private static Map<String,Object> document(java.sql.ResultSet r)throws java.sql.SQLException{return Map.of("document_id",r.getString(1),"title",r.getString(2),"source",r.getString(3),"created_at",r.getLong(4));}
    public List<Map<String,Object>> list(String session){return db.query("SELECT document_id,title,source,created_at FROM agent_document WHERE session_id=? ORDER BY created_at,document_id LIMIT ?",(r,i)->document(r),session,MAX_DOCUMENTS);}
    public boolean delete(String session,String document) {
        return store.sessionTransaction(session,()-> {
            db.update("DELETE FROM agent_chunk WHERE session_id=? AND document_id=?",session,document);
            return db.update("DELETE FROM agent_document WHERE session_id=? AND document_id=?",session,document)>0;
        });
    }
    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-min-score:0}")
    private double minScore=0;
    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-min-coverage:0}")
    private double minCoverage=0;
    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-relative-score:0}")
    private double relativeScore=0;
    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-max-per-document:10}")
    private int maxPerDocument=10;
    @jakarta.annotation.PostConstruct void validateRetrieval() {
        if(!Double.isFinite(minScore) || minScore<0 || !Double.isFinite(minCoverage) || minCoverage<0 || minCoverage>1 || !Double.isFinite(relativeScore) || relativeScore<0 || relativeScore>1 || maxPerDocument<1 || maxPerDocument>10)throw new IllegalArgumentException("invalid RAG quality limits");
    }
    public Map<String,Object> policy(){return Map.of("min_score",minScore,"min_coverage",minCoverage,"relative_score",relativeScore,"max_per_document",maxPerDocument);}
    private record Candidate(String id,String document,String title,String source,String body,Map<String,Integer> terms,int count){}
    @Override public List<Hit> retrieve(String session,String query,int topK,int characterBudget) {
        if(query==null || query.isBlank() || TextTerms.characters(query)>4000 || topK<1 || topK>10 || characterBudget<1 || characterBudget>8000)throw new IllegalArgumentException("invalid retrieval request");
        var terms=TextTerms.frequencies(query).keySet();if(terms.isEmpty())return List.of();
        if(sharedKnowledge!=null)return sharedKnowledge.retrieve(session,shared->rank(session,terms,topK,characterBudget,shared));
        return rank(session,terms,topK,characterBudget,List.of());
    }
    private List<Hit> rank(String session,Set<String> terms,int topK,int characterBudget,List<org.streamagent.domain.security.SharedKnowledge.Chunk> shared) {
        var candidates=db.query("SELECT c.chunk_id,c.document_id,d.title,d.source,c.body,c.term_frequencies,c.token_count FROM agent_chunk c JOIN agent_document d ON c.document_id=d.document_id AND c.session_id=d.session_id WHERE c.session_id=? ORDER BY c.chunk_id LIMIT ?",(r,i)-> {
            try{return new Candidate(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),json.readValue(r.getString(6),new TypeReference<Map<String,Integer>>(){}),r.getInt(7));}catch(Exception ex){throw new IllegalStateException("invalid retrieval index",ex);}
        },session,MAX_CHUNKS);
        candidates=new ArrayList<>(candidates);
        for(var chunk:shared)candidates.add(new Candidate(chunk.id(),chunk.document(),chunk.title(),chunk.source(),chunk.body(),chunk.terms(),chunk.count()));
        if(candidates.isEmpty())return List.of();
        double average=Math.max(1,candidates.stream().mapToInt(Candidate::count).average().orElse(1));
        var df=new HashMap<String,Integer>();for(var candidate:candidates)for(String term:terms)if(candidate.terms().containsKey(term))df.merge(term,1,Integer::sum);
        var ranked=new ArrayList<Hit>();
        for(var candidate:candidates) {
            double score=0;
            for(String term:terms) {
                int frequency=candidate.terms().getOrDefault(term,0);if(frequency==0)continue;
                double idf=Math.log(1+(candidates.size()-df.get(term)+0.5)/(df.get(term)+0.5));
                score+=idf*frequency*2.2/(frequency+1.2*(0.25+0.75*candidate.count()/average));
            }
            double coverage=terms.stream().filter(candidate.terms()::containsKey).count()/(double)terms.size();
            if(score>0 && score>=minScore && coverage>=minCoverage)ranked.add(new Hit(candidate.id(),candidate.document(),candidate.title(),candidate.source(),score,candidate.body()));
        }
        ranked.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Hit::chunk_id));
        var result=new ArrayList<Hit>();int remaining=characterBudget;
        double floor=ranked.isEmpty()?0:ranked.getFirst().score()*relativeScore;var perDocument=new HashMap<String,Integer>();
        for(var hit:ranked) {
            if(result.size()>=topK || remaining<=0)break;
            if(hit.score()<floor || perDocument.getOrDefault(hit.document_id(),0)>=maxPerDocument)continue;
            perDocument.merge(hit.document_id(),1,Integer::sum);
            String text=TextTerms.truncate(hit.text(),remaining);remaining-=TextTerms.characters(text);
            result.add(new Hit(hit.chunk_id(),hit.document_id(),hit.title(),hit.source(),hit.score(),text));
        }
        return List.copyOf(result);
    }
}
