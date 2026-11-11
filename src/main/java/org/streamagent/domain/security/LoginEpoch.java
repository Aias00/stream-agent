package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Tenant-serialized sequence numbers fence only accounts whose identity state changed. */
final class LoginEpoch {
    private LoginEpoch() {}

    static long current(JdbcTemplate db, String tenant) {
        var values =
                db.queryForList(
                        "SELECT login_epoch FROM agent_tenant_policy WHERE tenant_id=?",
                        Long.class,
                        tenant);
        long value = values.isEmpty() ? 0 : values.getFirst();
        if (value < 0) throw new IllegalStateException("invalid login epoch");
        return value;
    }

    static void advance(JdbcTemplate db, String tenant, String user) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("identity change requires a transaction");
        if (db.update(
                        "UPDATE agent_tenant_policy SET login_epoch=login_epoch+1 WHERE tenant_id=?"
                                + " AND login_epoch>=0 AND login_epoch<9223372036854775807",
                        tenant)
                != 1) throw new IllegalStateException("login epoch cannot advance");
        String sql =
                "UPDATE agent_user_account SET auth_epoch=(SELECT login_epoch FROM"
                        + " agent_tenant_policy WHERE tenant_id=?) WHERE tenant_id=?";
        if (user == null)
            db.update(
                    "UPDATE agent_tenant_policy SET auth_epoch=login_epoch WHERE tenant_id=?",
                    tenant);
        else db.update(sql + " AND user_id=?", tenant, tenant, user);
    }
}
