package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import db.migration.V30__scim_external_id_lookup;

import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.*;
import java.util.UUID;

class ScimExternalIdMigrationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externalIdsBecomeNonUniqueWithEitherH2IdentifierCase(boolean lowerCase) throws Exception {
        String url =
                "jdbc:h2:mem:scim-migration-"
                        + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER="
                        + lowerCase;
        try (var connection = DriverManager.getConnection(url, "sa", "");
                var sql = connection.createStatement()) {
            sql.execute(
                    "CREATE TABLE agent_scim_user (tenant_id VARCHAR(128),user_id"
                        + " VARCHAR(128),external_hash"
                        + " VARCHAR(64),UNIQUE(tenant_id,user_id),UNIQUE(tenant_id,external_hash))");
            sql.execute("INSERT INTO agent_scim_user VALUES('tenant','first','shared')");
            var context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V30__scim_external_id_lookup().migrate(context);
            assertEquals(
                    1,
                    sql.executeUpdate(
                            "INSERT INTO agent_scim_user VALUES('tenant','second','shared')"));
            assertThrows(
                    SQLException.class,
                    () ->
                            sql.executeUpdate(
                                    "INSERT INTO agent_scim_user"
                                            + " VALUES('tenant','first','different')"));
        }
    }
}
