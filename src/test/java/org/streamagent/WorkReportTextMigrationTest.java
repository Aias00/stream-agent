package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class WorkReportTextMigrationTest {
    @Test
    void expandingTextColumnsPreservesExistingReportsAndAttention() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            // Reconstruct V68 text columns while retaining a real work/Task/attention graph.
            f.base.db.execute(
                    "ALTER TABLE agent_work_report MODIFY COLUMN summary VARCHAR(2000) NOT NULL");
            f.base.db.execute(
                    "ALTER TABLE agent_work_attention MODIFY COLUMN question VARCHAR(2000) NOT"
                            + " NULL");
            f.base.db.update("DELETE FROM \"flyway_schema_history\" WHERE \"version\"='69'");
            String work = f.create("goal"), input = f.append(work);
            var dispatch = f.dispatch(work, input);
            f.complete(f.task(dispatch));
            var receipt =
                    f.work.report(
                            f.caller,
                            work,
                            "question",
                            f.revision(work),
                            (String) dispatch.get("attempt_id"),
                            "WAITING_INPUT",
                            "Existing question");
            var before = f.work.view(f.caller, work);
            var upgrade =
                    Flyway.configure()
                            .dataSource(f.base.db.getDataSource())
                            .target("69")
                            .outOfOrder(true)
                            .load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(before, f.work.view(f.caller, work));
            String text = "🙂".repeat(12000);
            f.base.db.update(
                    "UPDATE agent_work_report SET summary=? WHERE report_id=?",
                    text,
                    receipt.get("report_id"));
            f.base.db.update(
                    "UPDATE agent_work_attention SET question=? WHERE attention_id=?",
                    text,
                    receipt.get("attention_id"));
            assertEquals(
                    text,
                    f.base.db.queryForObject(
                            "SELECT question FROM agent_work_attention WHERE attention_id=?",
                            String.class,
                            receipt.get("attention_id")));
        }
    }
}
