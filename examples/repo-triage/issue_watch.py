"""Independent all-author Issue discovery; progress advances only after a complete scan."""
import datetime
import time
import urllib.parse
import triage

OVERLAP_SECONDS = 300


def parse_time(value):
    if not isinstance(value,str):raise ValueError('Missing GitHub issue timestamp')
    result=datetime.datetime.fromisoformat(value.replace('Z','+00:00'))
    if result.tzinfo is None:raise ValueError('GitHub issue timestamp must include timezone')
    return result.timestamp()


def iso(value):
    return datetime.datetime.fromtimestamp(value,datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def collect(store,github,repo,max_pages=10,lookback_hours=24,now=None):
    repo=triage.repository(repo)
    if type(lookback_hours) is not int or not 1<=lookback_hours<=168:raise ValueError('Issue lookback must be 1..168 hours')
    if type(max_pages) is not int or not 1<=max_pages<=100:raise ValueError('Issue pages must be 1..100')
    started=time.time() if now is None else now
    with store.db:
        store.db.execute('''CREATE TABLE IF NOT EXISTS issue_watch_cursors(
            repo TEXT PRIMARY KEY,since REAL NOT NULL,checked_at REAL,initialized_at REAL NOT NULL)''')
        # Freeze the initial boundary even if the first poll fails repeatedly across restarts.
        store.db.execute('INSERT OR IGNORE INTO issue_watch_cursors VALUES(?,?,NULL,?)',(repo,started-lookback_hours*3600,started))
    cursor=store.db.execute('SELECT * FROM issue_watch_cursors WHERE repo=?',(repo,)).fetchone()
    since=min(cursor['since'],started)-OVERLAP_SECONDS
    tracked={r['number'] for r in store.db.execute("SELECT number FROM items WHERE repo=? AND kind='ISSUE'",(repo,))}
    changed=0;observed=0;discovered=0
    for page in range(1,max_pages+1):
        query=urllib.parse.urlencode({'state':'all','sort':'updated','direction':'desc','since':iso(since),'per_page':100,'page':page})
        rows=github.get(f'/repos/{repo}/issues?'+query)
        if not isinstance(rows,list):raise ValueError('Invalid GitHub Issue listing')
        for issue in rows:
            if not isinstance(issue,dict):raise ValueError('Invalid GitHub Issue')
            if 'pull_request' in issue:continue
            # /issues includes PRs. Filter those before loading comments, independently of author.
            if issue.get('number') not in tracked and parse_time(issue.get('created_at'))<since:continue
            snapshot=github.snapshot(repo,issue)
            if snapshot['kind']!='ISSUE':raise ValueError('Issue discovery returned a PR')
            observed+=1;changed+=store.enqueue(snapshot)
            if snapshot['number'] not in tracked:discovered+=1
            tracked.add(snapshot['number'])
        if len(rows)<100:
            with store.db:
                store.db.execute('UPDATE issue_watch_cursors SET since=?,checked_at=? WHERE repo=?',(started,time.time(),repo))
            return {'repository':repo,'new_events':changed,'new_issues':discovered,'observed_issues':observed,'scope':'NEW_AND_TRACKED_ISSUES',
                    'author_filter':'ALL','checkpoint':iso(started),'initial_lookback_hours':lookback_hours}
    # Successfully enqueued pages are deduplicated on retry; never skip an incomplete window.
    raise triage.AdapterError('ISSUE_COLLECTION_PAGE_LIMIT')
