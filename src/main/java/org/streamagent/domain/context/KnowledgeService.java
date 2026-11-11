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
    @Override
    public boolean replaySafeBeforeModelAdmission() {
        return getClass() == KnowledgeService.class;
    }

    public static final int MAX_DOCUMENTS = 32, MAX_CHUNKS = 1024, MAX_DOCUMENT_CHARACTERS = 64000;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ObjectMapper json;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.SharedKnowledge sharedKnowledge;

    public KnowledgeService(JdbcTemplate db, DurableStore store, ObjectMapper json) {
        this.db = db;
        this.store = store;
        this.json = json;
    }

    public record IndexSpec(int chunk_characters, int overlap_characters) {
        public IndexSpec {
            if (chunk_characters < 200
                    || chunk_characters > 2000
                    || overlap_characters < 0
                    || overlap_characters > chunk_characters - 64)
                throw new IllegalArgumentException("invalid index settings");
        }

        public String version() {
            return "bm25-v1:" + chunk_characters + ":" + overlap_characters;
        }
    }

    public static final IndexSpec DEFAULT_INDEX = new IndexSpec(700, 80);

    public static final class Conflict extends RuntimeException {
        public Conflict() {
            super("document revision or identity changed");
        }
    }

    public static final class Missing extends RuntimeException {
        public Missing() {
            super("document not found");
        }
    }

    public static final class OriginalRequired extends RuntimeException {
        public OriginalRequired() {
            super("verified original document required");
        }
    }

    private record IndexedChunk(String body, String terms, int count) {}

    private record Prepared(
            String title,
            String source,
            String content,
            String format,
            String fingerprint,
            IndexSpec index,
            List<IndexedChunk> chunks) {}

    private record State(
            String id,
            String title,
            String source,
            String fingerprint,
            long revision,
            String format,
            String index,
            String content) {}

    private Prepared prepare(
            String title, String source, String content, String format, IndexSpec index) {
        if (title == null
                || title.isBlank()
                || title.length() > 256
                || source == null
                || source.length() > 512
                || content == null
                || content.isBlank()
                || TextTerms.characters(content) > MAX_DOCUMENT_CHARACTERS
                || content.codePoints().anyMatch(c -> c == 0 || c >= 0xD800 && c <= 0xDFFF))
            throw new IllegalArgumentException("invalid document");
        TextDocumentImport.format(format);
        var chunks = new ArrayList<IndexedChunk>();
        for (String body : split(content, index.chunk_characters(), index.overlap_characters())) {
            var terms = TextTerms.frequencies(body);
            chunks.add(
                    new IndexedChunk(
                            body,
                            store.json(terms),
                            terms.values().stream().mapToInt(Integer::intValue).sum()));
        }
        return new Prepared(
                title,
                source,
                content,
                format,
                TextTerms.hash(store.json(List.of(title, source, content))),
                index,
                List.copyOf(chunks));
    }

    public Map<String, Object> ingest(String session, String title, String source, String content) {
        return ingest(session, prepare(title, source, content, "text/plain", DEFAULT_INDEX));
    }

    public Map<String, Object> importDocument(
            String session, String title, String source, String format, String base64) {
        return ingest(
                session,
                prepare(
                        title,
                        source,
                        TextDocumentImport.decode(format, base64),
                        format,
                        DEFAULT_INDEX));
    }

    private Map<String, Object> ingest(String session, Prepared prepared) {
        return store.sessionTransaction(
                session,
                () -> {
                    var existing =
                            db.query(
                                    "SELECT"
                                        + " document_id,title,source,created_at,revision,content_format,index_version,updated_at"
                                        + " FROM agent_document WHERE session_id=? AND"
                                        + " fingerprint=?",
                                    (r, i) -> document(r),
                                    session,
                                    prepared.fingerprint());
                    if (!existing.isEmpty()) return existing.getFirst();
                    int documents =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_document WHERE session_id=?",
                                    Integer.class,
                                    session);
                    int chunks =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_chunk WHERE session_id=?",
                                    Integer.class,
                                    session);
                    if (documents >= MAX_DOCUMENTS
                            || chunks + prepared.chunks().size() > MAX_CHUNKS)
                        throw new IllegalArgumentException("knowledge quota exceeded");
                    String document = UUID.randomUUID().toString();
                    long at = store.now();
                    db.update(
                            "INSERT INTO"
                                + " agent_document(document_id,session_id,fingerprint,title,source,created_at,revision,content_format,index_version,original_content,updated_at)"
                                + " VALUES(?,?,?,?,?,?,1,?,?,?,?)",
                            document,
                            session,
                            prepared.fingerprint(),
                            prepared.title(),
                            prepared.source(),
                            at,
                            prepared.format(),
                            prepared.index().version(),
                            prepared.content(),
                            at);
                    insertChunks(session, document, 1, prepared.chunks());
                    return metadata(session, document);
                });
    }

    /** All parsing/index construction is complete before the active revision is mutated. */
    public Map<String, Object> replace(
            String session,
            String document,
            long expectedRevision,
            String title,
            String source,
            String content,
            String format,
            IndexSpec index) {
        validateRevision(expectedRevision);
        State current = state(session, document);
        requireRevision(current, expectedRevision);
        var prepared =
                prepare(
                        title,
                        source,
                        content,
                        format == null ? current.format() : format,
                        index == null ? parseIndex(current.index()) : index);
        return switchIndex(session, document, expectedRevision, prepared);
    }

    public Map<String, Object> rebuild(
            String session, String document, long expectedRevision, IndexSpec index) {
        validateRevision(expectedRevision);
        State current = state(session, document);
        requireRevision(current, expectedRevision);
        String content =
                current.content() == null ? restoreLegacy(session, current) : current.content();
        var prepared =
                prepare(
                        current.title(),
                        current.source(),
                        content,
                        current.format(),
                        index == null ? parseIndex(current.index()) : index);
        return switchIndex(session, document, expectedRevision, prepared);
    }

    private Map<String, Object> switchIndex(
            String session, String document, long expectedRevision, Prepared prepared) {
        return store.sessionTransaction(
                session,
                () -> {
                    State current = state(session, document);
                    requireRevision(current, expectedRevision);
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_document WHERE session_id=? AND"
                                            + " fingerprint=? AND document_id<>?",
                                    Integer.class,
                                    session,
                                    prepared.fingerprint(),
                                    document)
                            > 0) throw new Conflict();
                    int others =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_chunk WHERE session_id=? AND"
                                            + " document_id<>?",
                                    Integer.class,
                                    session,
                                    document);
                    if (others + prepared.chunks().size() > MAX_CHUNKS)
                        throw new IllegalArgumentException("knowledge quota exceeded");
                    long revision = expectedRevision + 1;
                    int changed =
                            db.update(
                                    "UPDATE agent_document SET"
                                        + " fingerprint=?,title=?,source=?,revision=?,content_format=?,index_version=?,original_content=?,updated_at=?"
                                        + " WHERE session_id=? AND document_id=? AND revision=?",
                                    prepared.fingerprint(),
                                    prepared.title(),
                                    prepared.source(),
                                    revision,
                                    prepared.format(),
                                    prepared.index().version(),
                                    prepared.content(),
                                    store.now(),
                                    session,
                                    document,
                                    expectedRevision);
                    if (changed != 1) throw new Conflict();
                    db.update(
                            "DELETE FROM agent_chunk WHERE session_id=? AND document_id=?",
                            session,
                            document);
                    insertChunks(session, document, revision, prepared.chunks());
                    return metadata(session, document);
                });
    }

    private void insertChunks(
            String session, String document, long revision, List<IndexedChunk> chunks) {
        var batch = new ArrayList<Object[]>();
        int ordinal = 0;
        for (var chunk : chunks) {
            // Repeatable within one version; different versions cannot reuse a prior citation
            // identity.
            String id =
                    UUID.nameUUIDFromBytes(
                                    (document + ":" + revision + ":" + ordinal)
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                            .toString();
            batch.add(
                    new Object[] {
                        id, document, session, ordinal++, chunk.body(), chunk.terms(), chunk.count()
                    });
        }
        db.batchUpdate(
                "INSERT INTO"
                    + " agent_chunk(chunk_id,document_id,session_id,ordinal,body,term_frequencies,token_count)"
                    + " VALUES(?,?,?,?,?,?,?)",
                batch);
    }

    private State state(String session, String document) {
        var found =
                db.query(
                        "SELECT"
                            + " document_id,title,source,fingerprint,revision,content_format,index_version,original_content"
                            + " FROM agent_document WHERE session_id=? AND document_id=?",
                        (r, i) ->
                                new State(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getString(4),
                                        r.getLong(5),
                                        r.getString(6),
                                        r.getString(7),
                                        r.getString(8)),
                        session,
                        document);
        if (found.isEmpty()) throw new Missing();
        return found.getFirst();
    }

    private Map<String, Object> metadata(String session, String document) {
        return db.query(
                        "SELECT"
                            + " document_id,title,source,created_at,revision,content_format,index_version,updated_at"
                            + " FROM agent_document WHERE session_id=? AND document_id=?",
                        (r, i) -> document(r),
                        session,
                        document)
                .getFirst();
    }

    private static void validateRevision(long revision) {
        if (revision < 1 || revision == Long.MAX_VALUE)
            throw new IllegalArgumentException("invalid document revision");
    }

    private static void requireRevision(State current, long revision) {
        if (current.revision() != revision) throw new Conflict();
    }

    private static IndexSpec parseIndex(String version) {
        if (version == null || !version.matches("bm25-v1:[0-9]{3,4}:[0-9]{1,4}"))
            throw new OriginalRequired();
        var fields = version.split(":");
        return new IndexSpec(Integer.parseInt(fields[1]), Integer.parseInt(fields[2]));
    }

    /**
     * Old versions did not store the original. Reconstruct only the known splitter and verify its
     * full fingerprint.
     */
    private String restoreLegacy(String session, State current) {
        if (!current.index().equals(DEFAULT_INDEX.version())) throw new OriginalRequired();
        var rows =
                db.query(
                        "SELECT ordinal,body FROM agent_chunk WHERE session_id=? AND document_id=?"
                                + " ORDER BY ordinal",
                        (r, i) -> Map.entry(r.getInt(1), r.getString(2)),
                        session,
                        current.id());
        var content = new StringBuilder();
        String previous = "";
        int ordinal = 0;
        for (var row : rows) {
            String body = row.getValue();
            int length = TextTerms.characters(body);
            if (row.getKey() != ordinal || length < 1 || length > 700) throw new OriginalRequired();
            if (ordinal++ == 0) content.append(body);
            else {
                if (TextTerms.characters(previous) != 700 || length <= 80)
                    throw new OriginalRequired();
                String suffix = previous.substring(previous.offsetByCodePoints(0, 620));
                if (!body.startsWith(suffix)) throw new OriginalRequired();
                content.append(body.substring(body.offsetByCodePoints(0, 80)));
            }
            previous = body;
            if (TextTerms.characters(content.toString()) > MAX_DOCUMENT_CHARACTERS)
                throw new OriginalRequired();
        }
        if (rows.isEmpty()
                || !TextTerms.hash(
                                store.json(
                                        List.of(
                                                current.title(),
                                                current.source(),
                                                content.toString())))
                        .equals(current.fingerprint())) throw new OriginalRequired();
        return content.toString();
    }

    public static List<String> split(String text, int size, int overlap) {
        if (text == null || size < 1 || overlap < 0 || overlap >= size)
            throw new IllegalArgumentException("invalid split request");
        var chunks = new ArrayList<String>();
        int[] points = text.codePoints().toArray();
        for (int start = 0; start < points.length; start += size - overlap) {
            chunks.add(new String(points, start, Math.min(size, points.length - start)));
            if (start + size >= points.length) break;
        }
        return chunks;
    }

    private static Map<String, Object> document(java.sql.ResultSet r) throws java.sql.SQLException {
        return Map.of(
                "document_id",
                r.getString(1),
                "title",
                r.getString(2),
                "source",
                r.getString(3),
                "created_at",
                r.getLong(4),
                "revision",
                r.getLong(5),
                "format",
                r.getString(6),
                "index_version",
                r.getString(7),
                "updated_at",
                r.getLong(8));
    }

    public List<Map<String, Object>> list(String session) {
        return db.query(
                "SELECT"
                    + " document_id,title,source,created_at,revision,content_format,index_version,updated_at"
                    + " FROM agent_document WHERE session_id=? ORDER BY created_at,document_id"
                    + " LIMIT ?",
                (r, i) -> document(r),
                session,
                MAX_DOCUMENTS);
    }

    public boolean delete(String session, String document) {
        return delete(session, document, null);
    }

    public boolean delete(String session, String document, Long expectedRevision) {
        if (expectedRevision != null) validateRevision(expectedRevision);
        return store.sessionTransaction(
                session,
                () -> {
                    if (expectedRevision != null)
                        requireRevision(state(session, document), expectedRevision);
                    db.update(
                            "DELETE FROM agent_chunk WHERE session_id=? AND document_id=?",
                            session,
                            document);
                    return db.update(
                                    "DELETE FROM agent_document WHERE session_id=? AND"
                                            + " document_id=?",
                                    session,
                                    document)
                            > 0;
                });
    }

    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-min-score:0}")
    private double minScore = 0;

    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-min-coverage:0}")
    private double minCoverage = 0;

    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-relative-score:0}")
    private double relativeScore = 0;

    @org.springframework.beans.factory.annotation.Value("${agent.context.rag-max-per-document:10}")
    private int maxPerDocument = 10;

    @jakarta.annotation.PostConstruct
    void validateRetrieval() {
        if (!Double.isFinite(minScore)
                || minScore < 0
                || !Double.isFinite(minCoverage)
                || minCoverage < 0
                || minCoverage > 1
                || !Double.isFinite(relativeScore)
                || relativeScore < 0
                || relativeScore > 1
                || maxPerDocument < 1
                || maxPerDocument > 10)
            throw new IllegalArgumentException("invalid RAG quality limits");
    }

    public Map<String, Object> policy() {
        return Map.of(
                "min_score",
                minScore,
                "min_coverage",
                minCoverage,
                "relative_score",
                relativeScore,
                "max_per_document",
                maxPerDocument);
    }

    private record Candidate(
            String id,
            String document,
            String title,
            String source,
            String body,
            Map<String, Integer> terms,
            int count,
            long revision,
            String index) {}

    @Override
    public List<Hit> retrieve(String session, String query, int topK, int characterBudget) {
        if (query == null
                || query.isBlank()
                || TextTerms.characters(query) > 4000
                || topK < 1
                || topK > 10
                || characterBudget < 1
                || characterBudget > 8000)
            throw new IllegalArgumentException("invalid retrieval request");
        var terms = TextTerms.frequencies(query).keySet();
        if (terms.isEmpty()) return List.of();
        if (sharedKnowledge != null)
            return sharedKnowledge.retrieve(
                    session, shared -> rank(session, terms, topK, characterBudget, shared));
        return rank(session, terms, topK, characterBudget, List.of());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    @Override
    public List<Hit> retrieveForRun(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String query,
            int topK,
            int characterBudget) {
        return retrieveForOwner(run, "context", query, topK, characterBudget);
    }

    public List<Hit> retrieveForTool(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String call,
            String query,
            int topK,
            int characterBudget) {
        return retrieveForOwner(run, call, query, topK, characterBudget);
    }

    private List<Hit> retrieveForOwner(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String owner,
            String query,
            int topK,
            int characterBudget) {
        if (agentAcl == null) return retrieve(run.sessionId(), query, topK, characterBudget);
        if (query == null
                || query.isBlank()
                || TextTerms.characters(query) > 4000
                || topK < 1
                || topK > 10
                || characterBudget < 1
                || characterBudget > 8000)
            throw new IllegalArgumentException("invalid retrieval request");
        var terms = TextTerms.frequencies(query).keySet();
        var sources = new HashMap<String, String>();
        boolean local = agentAcl.allowsResource(run.id(), "knowledge:session:self", "read");
        var decisions = new HashMap<String, Boolean>();
        java.util.function.Function<
                        List<org.streamagent.domain.security.SharedKnowledge.Chunk>, List<Hit>>
                select =
                        shared -> {
                            var allowed =
                                    shared.stream()
                                            .filter(
                                                    c ->
                                                            decisions.computeIfAbsent(
                                                                    c.library(),
                                                                    id ->
                                                                            agentAcl.allowsResource(
                                                                                    run.id(),
                                                                                    "knowledge:library:"
                                                                                            + id,
                                                                                    "read")))
                                            .toList();
                            allowed.forEach(
                                    c -> sources.put(c.id(), "knowledge:library:" + c.library()));
                            return rank(
                                    run.sessionId(), terms, topK, characterBudget, allowed, local);
                        };
        var hits =
                sharedKnowledge == null
                        ? select.apply(List.of())
                        : sharedKnowledge.retrieve(
                                run.sessionId(),
                                library ->
                                        decisions.computeIfAbsent(
                                                library,
                                                id ->
                                                        agentAcl.allowsResource(
                                                                run.id(),
                                                                "knowledge:library:" + id,
                                                                "read")),
                                select);
        var recheck = new HashMap<String, Boolean>();
        var visible =
                hits.stream()
                        .filter(
                                hit ->
                                        recheck.computeIfAbsent(
                                                sources.getOrDefault(
                                                        hit.chunk_id(), "knowledge:session:self"),
                                                resource ->
                                                        agentAcl.allowsResource(
                                                                run.id(), resource, "read")))
                        .toList();
        agentAcl.recordReads(
                run,
                owner,
                visible.stream()
                        .map(hit -> sources.getOrDefault(hit.chunk_id(), "knowledge:session:self"))
                        .distinct()
                        .toList());
        return visible;
    }

    private List<Hit> rank(
            String session,
            Set<String> terms,
            int topK,
            int characterBudget,
            List<org.streamagent.domain.security.SharedKnowledge.Chunk> shared) {
        return rank(session, terms, topK, characterBudget, shared, true);
    }

    private List<Hit> rank(
            String session,
            Set<String> terms,
            int topK,
            int characterBudget,
            List<org.streamagent.domain.security.SharedKnowledge.Chunk> shared,
            boolean local) {
        var candidates =
                local
                        ? db.query(
                                "SELECT"
                                    + " c.chunk_id,c.document_id,d.title,d.source,c.body,c.term_frequencies,c.token_count,d.revision,d.index_version"
                                    + " FROM agent_chunk c JOIN agent_document d ON"
                                    + " c.document_id=d.document_id AND c.session_id=d.session_id"
                                    + " WHERE c.session_id=? ORDER BY c.chunk_id LIMIT ?",
                                (r, i) -> {
                                    try {
                                        return new Candidate(
                                                r.getString(1),
                                                r.getString(2),
                                                r.getString(3),
                                                r.getString(4),
                                                r.getString(5),
                                                json.readValue(
                                                        r.getString(6),
                                                        new TypeReference<
                                                                Map<String, Integer>>() {}),
                                                r.getInt(7),
                                                r.getLong(8),
                                                r.getString(9));
                                    } catch (Exception ex) {
                                        throw new IllegalStateException(
                                                "invalid retrieval index", ex);
                                    }
                                },
                                session,
                                MAX_CHUNKS)
                        : List.<Candidate>of();
        candidates = new ArrayList<>(candidates);
        for (var chunk : shared)
            candidates.add(
                    new Candidate(
                            chunk.id(),
                            chunk.document(),
                            chunk.title(),
                            chunk.source(),
                            chunk.body(),
                            chunk.terms(),
                            chunk.count(),
                            0,
                            "unknown"));
        if (candidates.isEmpty()) return List.of();
        double average =
                Math.max(1, candidates.stream().mapToInt(Candidate::count).average().orElse(1));
        var df = new HashMap<String, Integer>();
        for (var candidate : candidates)
            for (String term : terms)
                if (candidate.terms().containsKey(term)) df.merge(term, 1, Integer::sum);
        var ranked = new ArrayList<Hit>();
        for (var candidate : candidates) {
            double score = 0;
            for (String term : terms) {
                int frequency = candidate.terms().getOrDefault(term, 0);
                if (frequency == 0) continue;
                double idf =
                        Math.log(
                                1
                                        + (candidates.size() - df.get(term) + 0.5)
                                                / (df.get(term) + 0.5));
                score +=
                        idf
                                * frequency
                                * 2.2
                                / (frequency + 1.2 * (0.25 + 0.75 * candidate.count() / average));
            }
            double coverage =
                    terms.stream().filter(candidate.terms()::containsKey).count()
                            / (double) terms.size();
            if (score > 0 && score >= minScore && coverage >= minCoverage)
                ranked.add(
                        new Hit(
                                candidate.id(),
                                candidate.document(),
                                candidate.title(),
                                candidate.source(),
                                score,
                                candidate.body(),
                                candidate.revision(),
                                candidate.index()));
        }
        ranked.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Hit::chunk_id));
        var result = new ArrayList<Hit>();
        int remaining = characterBudget;
        double floor = ranked.isEmpty() ? 0 : ranked.getFirst().score() * relativeScore;
        var perDocument = new HashMap<String, Integer>();
        for (var hit : ranked) {
            if (result.size() >= topK || remaining <= 0) break;
            if (hit.score() < floor
                    || perDocument.getOrDefault(hit.document_id(), 0) >= maxPerDocument) continue;
            perDocument.merge(hit.document_id(), 1, Integer::sum);
            String text = TextTerms.truncate(hit.text(), remaining);
            remaining -= TextTerms.characters(text);
            result.add(
                    new Hit(
                            hit.chunk_id(),
                            hit.document_id(),
                            hit.title(),
                            hit.source(),
                            hit.score(),
                            text,
                            hit.document_revision(),
                            hit.index_version()));
        }
        return List.copyOf(result);
    }
}
