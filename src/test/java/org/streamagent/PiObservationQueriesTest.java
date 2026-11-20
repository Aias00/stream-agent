package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.streamagent.infrastructure.persistence.PiObservationQueries;
import java.util.*;

/** Exercises the shared read boundary with forged identities and optional table loss. */
class PiObservationQueriesTest {
    JdbcTemplate database(boolean pool) {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1", "sa", ""));
        String columns = "(snapshot_json VARCHAR(40000),run_id VARCHAR(40),session_id VARCHAR(40),execution_epoch BIGINT,created_at BIGINT,observed_at BIGINT)";
        db.execute("CREATE TABLE agent_pi_observation"+columns);
        if (pool) db.execute("CREATE TABLE agent_pi_pool_observation"+columns);
        db.execute("CREATE TABLE agent_tool_call(call_id VARCHAR(40),execution_epoch BIGINT,ordinal INT,status VARCHAR(40),created_at BIGINT,finished_at BIGINT,run_id VARCHAR(40),session_id VARCHAR(40))");
        return db;
    }

    @Test
    void filtersRunSessionEpochRetentionAndCapsObservationsAndToolReceipts() {
        var db=database(true);long now=2_000_000_000L;
        for(int i=0;i<18;i++) db.update("INSERT INTO agent_pi_pool_observation VALUES(?,?,?,?,?,?)", "{\"ordinal\":"+i+"}","run","session",2,now,now+i);
        for (String[] identity : List.of(new String[]{"other","session","2"},new String[]{"run","other","2"},new String[]{"run","session","1"}))
            db.update("INSERT INTO agent_pi_observation VALUES(?,?,?,?,?,?)", "{\"forged\":true}",identity[0],identity[1],Long.valueOf(identity[2]),now,now+999);
        db.update("INSERT INTO agent_pi_observation VALUES(?,?,?,?,?,?)", "{\"expired\":true}","run","session",2,0,now+1000);
        for(int i=0;i<101;i++) db.update("INSERT INTO agent_tool_call VALUES(?,?,?,?,?,?,?,?)", "call"+i,2,i,"UNKNOWN",now,null,"run","session");
        var result=PiObservationQueries.readOwned(db,"run","session",2,now);
        var attempts=(List<?>)result.get("attempts");
        assertEquals(16,attempts.size());assertEquals(true,result.get("attempts_truncated"));
        assertFalse(attempts.toString().contains("forged"));assertFalse(attempts.toString().contains("expired"));
        assertEquals(false,result.get("authoritative"));assertEquals(false,result.get("missing_usage_is_zero"));
        assertEquals(100,((List<?>)result.get("tool_receipts")).size());assertEquals(true,result.get("tool_receipts_truncated"));
        assertEquals("best_effort",result.get("availability"));
        assertEquals(101,db.queryForObject("SELECT COUNT(*) FROM agent_tool_call WHERE status='UNKNOWN'",Integer.class));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM agent_pi_observation",Integer.class));
    }

    @Test
    void absentOptionalPoolFallsBackAndMalformedSnapshotDoesNotInventCoverage() {
        var db=database(false);long now=2_000_000_000L;
        db.update("INSERT INTO agent_pi_observation VALUES(?,?,?,?,?,?)","{\"valid\":true}","run","session",1,now,now);
        assertEquals("best_effort",PiObservationQueries.readOwned(db,"run","session",1,now).get("availability"));
        db.update("UPDATE agent_pi_observation SET snapshot_json='invalid-json'");
        var result=PiObservationQueries.readOwned(db,"run","session",1,now);
        assertEquals("unavailable",result.get("availability"));assertEquals("partial_even_when_no_drops_reported",result.get("coverage"));
        assertEquals(false,result.get("authoritative"));assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_pi_observation",Integer.class));
    }
}
