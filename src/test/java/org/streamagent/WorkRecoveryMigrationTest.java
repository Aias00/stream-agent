package org.streamagent;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class WorkRecoveryMigrationTest {
 @Test void upgradeFrom67PreservesExistingRunsAndCreatesNoRecoveryOrTasks() {
  try(var f=new DurableStoreTest.Fixture("h2")) {
   var old=Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).target("67").load();old.clean();old.migrate();
   var binding=DurableStoreTest.bind(f.store);String id=f.store.accept(binding,DurableStoreTest.command(1,"existing")).runId();var before=f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?",id);
   var upgrade=Flyway.configure().dataSource(f.db.getDataSource()).target("68").load();assertEquals(1,upgrade.migrate().migrationsExecuted);assertEquals(0,upgrade.migrate().migrationsExecuted);
   assertEquals(before,f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?",id));assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM agent_work_recovery",Integer.class));
  }
 }
}
