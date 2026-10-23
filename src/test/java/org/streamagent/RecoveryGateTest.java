package org.streamagent;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.recovery.RecoveryState;
import org.streamagent.infrastructure.output.RedisOutputCache;
import java.util.UUID;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryGateTest {
    static Stream<String> databases(){return DurableStoreTest.databases();}
    @ParameterizedTest @MethodSource("databases") void freshSchemaIsReadyAndRestoredIdentityAlwaysGetsANewCacheNamespace(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            assertDoesNotThrow(()->RecoveryState.requireReady(f.db.getDataSource()));
            assertEquals("test:session:s",new RedisOutputCache(null,false,"test",10,60,f.db.getDataSource()).key("s"));
            String id=UUID.randomUUID().toString();f.db.update("UPDATE agent_recovery_state SET quarantined=1,backup_id=?,recovery_id=?,restored_at=1 WHERE state_id=1",UUID.randomUUID().toString(),id);
            assertThrows(IllegalStateException.class,()->RecoveryState.requireReady(f.db.getDataSource()));
            assertThrows(IllegalStateException.class,()->new RedisOutputCache(null,true,"test",10,60,f.db.getDataSource()));
            // Simulate a later separately approved activation; the restore ID must remain part of cache keys.
            f.db.update("UPDATE agent_recovery_state SET quarantined=0 WHERE state_id=1");
            assertEquals("test:restore:"+id+":session:s",new RedisOutputCache(null,false,"test",10,60,f.db.getDataSource()).key("s"));
            String next=UUID.randomUUID().toString();f.db.update("UPDATE agent_recovery_state SET recovery_id=? WHERE state_id=1",next);
            assertEquals("test:restore:"+next+":session:s",new RedisOutputCache(null,false,"test",10,60,f.db.getDataSource()).key("s"));
            f.db.update("UPDATE agent_recovery_state SET backup_id=NULL WHERE state_id=1");assertThrows(IllegalStateException.class,()->RecoveryState.requireReady(f.db.getDataSource()));
            f.db.update("DELETE FROM agent_recovery_state");assertThrows(IllegalStateException.class,()->RecoveryState.requireReady(f.db.getDataSource()));
        }
    }
    public static class V999__must_not_run extends org.flywaydb.core.api.migration.BaseJavaMigration {
        @Override public void migrate(org.flywaydb.core.api.migration.Context context)throws Exception {try(var sql=context.getConnection().createStatement()){sql.execute("CREATE TABLE forbidden_restore_migration(id INT PRIMARY KEY)");}}
    }
    @ParameterizedTest @MethodSource("databases") void quarantineBlocksFutureMigrationsBeforeAnyDdlRuns(String backend) {
        try(var f=new DurableStoreTest.Fixture(backend)) {
            f.db.update("UPDATE agent_recovery_state SET quarantined=1,backup_id=?,recovery_id=?,restored_at=1",UUID.randomUUID().toString(),UUID.randomUUID().toString());
            String version=org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).load().info().current().getVersion().getVersion();
            var flyway=org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).javaMigrations(new V999__must_not_run()).load();
            assertThrows(IllegalStateException.class,()->org.springframework.test.util.ReflectionTestUtils.<org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy>invokeMethod(new org.streamagent.bootstrap.ApplicationConfiguration(),"recoveryMigrationStrategy").migrate(flyway));
            assertEquals(0,f.db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name)='forbidden_restore_migration'",Integer.class));
            assertEquals(version,flyway.info().current().getVersion().getVersion());
        }
    }
    @org.junit.jupiter.api.Test void reservedEmptyRestoreDatabaseCannotBeMistakenForAFreshDeployment() {
        var source=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:agent_restore_orphan_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        assertThrows(IllegalStateException.class,()->RecoveryState.requireMigrationAllowed(source));
        assertEquals(0,new org.springframework.jdbc.core.JdbcTemplate(source).queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='PUBLIC'",Integer.class));
    }

}
