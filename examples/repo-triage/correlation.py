"""Durable, opt-in correlation across independent standard Task traces."""

def final_reference(store, row):
    with store.db:
        store.db.execute('CREATE TABLE IF NOT EXISTS execution_correlations(event_id INTEGER PRIMARY KEY,correlation_id TEXT NOT NULL)')
        store.db.execute('CREATE TABLE IF NOT EXISTS execution_trace_names(event_id INTEGER PRIMARY KEY,trace_name TEXT NOT NULL)')
        # A legacy DISPATCHING event may have committed remotely without a receipt.
        # Do not alter its request fingerprint on upgrade.
        if row['state'] != 'DISPATCHING':
            existing = store.db.execute('SELECT 1 FROM execution_correlations WHERE event_id=?', (row['id'],)).fetchone()
            if not existing and 'repo' in row.keys() and 'number' in row.keys():
                store.db.execute('INSERT OR IGNORE INTO execution_trace_names VALUES(?,?)', (row['id'], f"{row['repo']} #{row['number']} · {'repository task'}"))
            store.db.execute('INSERT OR IGNORE INTO execution_correlations VALUES(?,?)', (row['id'], row['event_key']))
    previous = store.db.execute('SELECT correlation_id FROM execution_correlations WHERE event_id=?', (row['id'],)).fetchone()
    reference = {'correlation_id': previous['correlation_id'], 'step_id': 'final'} if previous else {}
    name = store.db.execute('SELECT trace_name FROM execution_trace_names WHERE event_id=?', (row['id'],)).fetchone()
    if name and previous:
        reference['trace_name'] = name['trace_name']
    return reference
