package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.review.BrowserReviewAccess;

import java.nio.file.*;
import java.util.*;

/** Origin-only operator tool. No Spring server, scheduler, Flyway repair or automatic bootstrap. */
public final class BrowserAuthorityMigration {
    public static void main(String[] args) throws Exception {
        if (args.length != 3
                || !Set.of("plan", "apply", "rollback-plan", "rollback").contains(args[0]))
            throw new IllegalArgumentException(
                    "usage: plan|apply|rollback-plan|rollback PRIVATE_DB_PROPERTIES"
                            + " REVIEWED_REQUEST_JSON");
        var json = new ObjectMapper();
        var request = json.readTree(Files.readString(Path.of(args[2])));
        var settings = new Properties();
        try (var in = Files.newInputStream(Path.of(args[1]))) {
            settings.load(in);
        }
        var ds =
                new DriverManagerDataSource(
                        settings.getProperty("url"),
                        settings.getProperty("username"),
                        settings.getProperty("password"));
        var db = new JdbcTemplate(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var audit = new AdminAudit(db, json);
        var authority = new PlatformAuthorities(db, tx, audit);
        boolean writes = Set.of("apply", "rollback").contains(args[0]);
        if (writes
                && (!"origin-reviewed-unified-role-login"
                                .equals(request.path("executionAuthority").asText())
                        || !request.path("approved").asBoolean()
                        || request.path("authoritySource").asText().isBlank()))
            throw new IllegalArgumentException("explicit reviewed origin authorization required");
        // No credentials or arbitrary DB exceptions are included in output.
        Object result;
        if (args[0].startsWith("rollback")) {
            if (!request.path("legacyConfigurationRestored").asBoolean())
                throw new IllegalArgumentException(
                        "restore reviewed rollback auth/UI config before sole-admin bootstrap"
                                + " rollback");
            result =
                    writes
                            ? Map.of(
                                    "revision",
                                    authority.rollbackBootstrap(
                                            request.path("bootstrapOperationId").asText(),
                                            request.path("expectedRevision").asLong(-1),
                                            request.path("authoritySource").asText(),
                                            "origin-migration"))
                            : Map.of(
                                    "writes",
                                    false,
                                    "revision",
                                    authority.revision(),
                                    "bootstrapOperationId",
                                    request.path("bootstrapOperationId").asText());
        } else if (request.has("administrator")) {
            var c =
                    json.treeToValue(
                            request.get("administrator"), PlatformAuthorities.Change.class);
            result =
                    writes
                            ? Map.of("revision", authority.apply(c, "origin-migration", true))
                            : authority.plan(c);
        } else if (request.has("repositoryMapping")) {
            var mapping =
                    json.treeToValue(
                            request.get("repositoryMapping"), BrowserReviewAccess.Mapping.class);
            var access = new BrowserReviewAccess(db);
            result =
                    writes
                            ? tx.execute(
                                    s ->
                                            Map.of(
                                                    "revision",
                                                    access.apply(
                                                            mapping,
                                                            authority,
                                                            audit,
                                                            "origin-migration")))
                            : access.plan(mapping, authority);
        } else
            throw new IllegalArgumentException("exact administrator or repositoryMapping required");
        System.out.println(json.writeValueAsString(result));
    }
}
