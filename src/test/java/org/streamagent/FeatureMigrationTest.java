package org.streamagent;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class FeatureMigrationTest {
 @Test void replacingAppliedRepeatablesPreservesReceiptsAndBackfillsOnlyMissingAttempts()throws Exception {
  try(var f=new TaskRoutingTest.Fixture()) {
   var incidents=RoutedIncidentsTest.service(f);
   String existing=(String)incidents.report(f.caller,RoutedIncidentsTest.report("existing-receipt")).get("incident_id");
   String missing=(String)incidents.report(f.caller,RoutedIncidentsTest.report("missing-receipt")).get("incident_id");
   String pending=(String)incidents.report(f.caller,RoutedIncidentsTest.report("no-decision")).get("incident_id");
   f.base.db.update("UPDATE agent_routed_incident SET attempt_no=2,decision_id='source-decision',task_id='source-task',updated_at=123 WHERE incident_id IN (?,?)",existing,missing);
   f.base.db.update("INSERT INTO agent_incident_handler_attempt(incident_id,attempt_no,decision_id,task_id,created_at) VALUES(?,2,'retained-decision','retained-task',100)",existing);
   var receipt=f.base.db.queryForMap("SELECT * FROM agent_incident_handler_attempt WHERE incident_id=?",existing);
   // Reconstruct the former repeatable history while retaining the installed tables, indexes and data.
   assertEquals(15,f.base.db.update("UPDATE \"flyway_schema_history\" SET \"version\"=NULL,\"script\"=CONCAT('R__',SUBSTRING(\"script\",6)) WHERE CAST(\"version\" AS INT) BETWEEN 83 AND 97"));
   assertEquals(1,f.base.db.update("DELETE FROM \"flyway_schema_history\" WHERE \"version\"='98'"));
   var properties=new Properties();try(var input=getClass().getResourceAsStream("/application.properties")){properties.load(input);}
   assertEquals("*:future,repeatable:missing",properties.getProperty("spring.flyway.ignore-migration-patterns"));
   var upgrade=Flyway.configure().dataSource(f.base.db.getDataSource()).ignoreMigrationPatterns(properties.getProperty("spring.flyway.ignore-migration-patterns").split(",")).load();
   assertEquals(16,upgrade.migrate().migrationsExecuted);assertEquals("98",upgrade.info().current().getVersion().toString());upgrade.validate();
   assertEquals(receipt,f.base.db.queryForMap("SELECT * FROM agent_incident_handler_attempt WHERE incident_id=?",existing));
   assertEquals("source-decision",f.base.db.queryForObject("SELECT decision_id FROM agent_incident_handler_attempt WHERE incident_id=?",String.class,missing));
   assertEquals("source-task",f.base.db.queryForObject("SELECT task_id FROM agent_incident_handler_attempt WHERE incident_id=?",String.class,missing));
   assertEquals(123L,f.base.db.queryForObject("SELECT created_at FROM agent_incident_handler_attempt WHERE incident_id=?",Long.class,missing));
   assertEquals(0,f.base.db.queryForObject("SELECT COUNT(*) FROM agent_incident_handler_attempt WHERE incident_id=?",Integer.class,pending));
   assertEquals(0,upgrade.migrate().migrationsExecuted);
  }
 }
}
