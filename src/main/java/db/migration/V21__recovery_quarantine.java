package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.streamagent.infrastructure.recovery.RecoveryState;

public class V21__recovery_quarantine extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var sql = context.getConnection().createStatement()) {
            sql.execute(RecoveryState.DDL);
            sql.execute(
                    "INSERT INTO "
                            + RecoveryState.TABLE
                            + "(state_id,quarantined,restored_at) VALUES(1,0,0)");
        }
    }
}
