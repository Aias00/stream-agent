"""Durable, opt-in correlation across independent standard Task traces."""

def final_reference(store, row):
    with store.db:
        store.db.execute('CREATE TABLE IF NOT EXISTS execution_correlations(event_id INTEGER PRIMARY KEY,correlation_id TEXT NOT NULL)')
        # A legacy DISPATCHING event may have committed remotely without a receipt.
        # Do not alter its request fingerprint on upgrade.
        if row['state'] != 'DISPATCHING':
            store.db.execute('INSERT OR IGNORE INTO execution_correlations VALUES(?,?)', (row['id'], row['event_key']))
    previous = store.db.execute('SELECT correlation_id FROM execution_correlations WHERE event_id=?', (row['id'],)).fetchone()
    return {'correlation_id': previous['correlation_id'], 'step_id': 'final'} if previous else {}
