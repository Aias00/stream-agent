package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class OrganizationConnectionPoolTest {
    @Test
    void memberAndRolesCanBeReadWithOneDatabaseConnection() {
        try (var source = new HikariDataSource()) {
            source.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            source.setUsername("sa");
            source.setMaximumPoolSize(1);
            source.setMinimumIdle(1);
            source.setConnectionTimeout(300);
            var db = new JdbcTemplate(source);
            db.execute(
                    "CREATE TABLE agent_org_member(tenant_id VARCHAR(128),user_id"
                            + " VARCHAR(128),revision BIGINT,display_name VARCHAR(128),enabled"
                            + " INT,updated_at BIGINT)");
            db.execute(
                    "CREATE TABLE agent_org_member_role(tenant_id VARCHAR(128),user_id"
                            + " VARCHAR(128),role_id VARCHAR(64))");
            db.update("INSERT INTO agent_org_member VALUES('team','alice',3,'Alice',1,42)");
            db.update(
                    "INSERT INTO agent_org_member_role"
                            + " VALUES('team','alice','reader'),('team','alice','writer')");
            var access =
                    new OrganizationAccess(
                            db,
                            new ObjectMapper(),
                            mock(TenantGovernance.class),
                            mock(DurableStore.class),
                            mock(AdminAudit.class));
            var member = access.member("team", "alice");
            assertEquals(
                    new OrganizationAccess.Member(
                            "alice", 3, "Alice", true, Set.of("reader", "writer"), 42),
                    member);
            assertEquals(
                    new OrganizationAccess.Member("missing", 0, "missing", false, Set.of(), 0),
                    access.member("team", "missing"));
            assertEquals(0, source.getHikariPoolMXBean().getThreadsAwaitingConnection());
        }
    }
}
