package org.streamagent.infrastructure.persistence;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
class OutboxRepositoryBoundaryTest {
 @Test void preservesPerSessionOrderRetryDeadlineAndCallerRollback() {
  var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");var db=new JdbcTemplate(ds);
  db.execute("CREATE TABLE agent_event(event_id VARCHAR(40) PRIMARY KEY,event_payload VARBINARY(40))");
  db.execute("CREATE TABLE agent_outbox(event_id VARCHAR(40),session_id VARCHAR(40),server_seq BIGINT,published INT DEFAULT 0,attempts INT DEFAULT 0,available_at BIGINT DEFAULT 0)");
  for(int i=1;i<=3;i++){db.update("INSERT INTO agent_event VALUES(?,?)","e"+i,new byte[]{(byte)i});db.update("INSERT INTO agent_outbox(event_id,session_id,server_seq) VALUES(?,?,?)","e"+i,i==3?"s2":"s1",i==2?2:1);}
  var outbox=new OutboxRepository(db,()->100L);assertEquals(List.of("e1","e3"),outbox.pending(10).stream().map(DurableStore.Pending::id).toList());
  var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));assertThrows(IllegalStateException.class,()->tx.execute(status->{outbox.published("e1");throw new IllegalStateException("rollback");}));
  assertEquals(0,db.queryForObject("SELECT published FROM agent_outbox WHERE event_id='e1'",Integer.class));
  outbox.retry("e1");assertEquals(List.of("e3"),outbox.pending(10).stream().map(DurableStore.Pending::id).toList());
  outbox.published("e1");assertEquals(List.of("e2","e3"),outbox.pending(10).stream().map(DurableStore.Pending::id).toList());
  assertEquals(0,outbox.discard(true,true));assertEquals(0,outbox.discard(false,false));assertEquals(2,outbox.discard(false,true));
  assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_outbox",Integer.class));
  db.execute("DROP ALL OBJECTS");
 }
}
