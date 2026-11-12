#!/usr/bin/env python3
"""Publish validated PR recommendations as commit-bound GitHub reviews with explicit verdicts."""
import argparse
import contextlib
import json
import os
import re
import subprocess
import sys
import sqlite3
import time
import triage
import approval


def github_from_env():
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    if not token:
        value = subprocess.run(['gh', 'auth', 'token', '--hostname', 'github.com'], capture_output=True, text=True, timeout=10)
        if value.returncode:
            raise ValueError('Configure a GitHub credential with Pull requests: write permission')
        token = value.stdout.strip()
    from github_http import client
    return client(token)


class Publisher:
    def __init__(self, store, github, refresh_on_change=False,tools=None):
        self.store, self.github = store, github
        self.refresh_on_change = refresh_on_change
        import ci_refresh
        ci_refresh.initialize(store)
        from delivery_tools import Denied
        self.tools=tools if tools is not None else Denied()
        with store.db:
            store.db.execute('''CREATE TABLE IF NOT EXISTS github_reviews(
                event_id INTEGER PRIMARY KEY REFERENCES events(id), body TEXT NOT NULL,
                commit_sha TEXT NOT NULL, author_id INTEGER NOT NULL, state TEXT NOT NULL,
                review_id INTEGER, url TEXT)''')
            store.db.execute("""CREATE TABLE IF NOT EXISTS github_review_deliveries(
                event_id INTEGER NOT NULL, action TEXT NOT NULL, body TEXT NOT NULL,
                commit_sha TEXT NOT NULL, author_id INTEGER NOT NULL, state TEXT NOT NULL,
                review_id INTEGER, url TEXT, PRIMARY KEY(event_id,action))""")
            store.db.execute("""INSERT OR IGNORE INTO github_review_deliveries
                SELECT event_id,'COMMENT',body,commit_sha,author_id,state,review_id,url FROM github_reviews r WHERE NOT EXISTS(SELECT 1 FROM github_review_deliveries d WHERE d.event_id=r.event_id)""")
            store.db.execute("CREATE TABLE IF NOT EXISTS github_review_policy(event_id INTEGER PRIMARY KEY, proposed TEXT, effective TEXT, reason TEXT)")

    def publication_skip(self, row):
        """Recognize intentional no-result work and local closure before validation."""
        if not row:return None
        if row['state']=='DONE' and not row['result'] and not row['task_id'] and not row['attempt_id']:
            diagnostic=self.store.db.execute('SELECT code FROM event_diagnostics WHERE event_id=?',(row['id'],)).fetchone()
            if diagnostic and diagnostic['code']=='REVIEW_NO_DIFF':
                return {'state':'SKIPPED','code':'REVIEW_NO_DIFF'}
        snapshot=json.loads(row['payload'])
        import merged_lifecycle,closed_lifecycle
        if snapshot.get('merged') is True or merged_lifecycle.merged(self.store,row['repo'],row['number']):
            return {'state':'SKIPPED','code':'PR_MERGED'}
        if snapshot.get('state')=='closed' or closed_lifecycle.verified_closed(self.store,row['repo'],row['number']):
            return {'state':'SKIPPED','code':'PR_CLOSED'}
        return None

    def publish(self, repo, number):
        row = self.store.db.execute('''SELECT * FROM events WHERE repo=? AND number=?
            ORDER BY id DESC LIMIT 1''', (repo, number)).fetchone()
        skipped=self.publication_skip(row)
        if skipped:return skipped
        if not row or row['state'] != 'DONE' or not row['result']:
            raise ValueError('Latest event must have a validated completed recommendation')
        import review_history
        if review_history.expired(self.store,row['id']):return {'state':'SKIPPED','code':'EVIDENCE_HISTORY_EXPIRED'}
        snapshot = json.loads(row['payload'])
        result = triage.validate_result(json.loads(row['result']))
        sha = snapshot.get('head_sha', '')
        if snapshot['kind'] != 'PR' or not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}', sha):
            raise ValueError('A PR with immutable head SHA is required')
        if result['decision'] != 'RECOMMENDATION':
            raise ValueError('Clarifications are not publishable recommendations')
        actor = self.github.request('GET', '/user')['id']
        path = f'/repos/{repo}/pulls/{number}'
        live = self.github.request('GET', path)
        if live.get('state') != 'open' or live.get('merged'):
            return {'state': 'SKIPPED', 'code': 'PR_CLOSED'}
        if (live.get('head') or {}).get('sha') != sha:
            return {'state': 'SKIPPED', 'code': 'HEAD_CHANGED'}
        evidence=approval.frozen_document(self.store,row)
        if evidence and 'batch_review' in evidence:
            import batched_review
            evidence=batched_review.verified(self.store,row,evidence)
            if evidence and evidence.get('base_sha')!=(live.get('base') or {}).get('sha'):
                return {'state':'SKIPPED','code':'BASE_CHANGED'}
        import ci_refresh
        refreshed=ci_refresh.pending(self.store,row['id'])
        if refreshed and evidence:
            if snapshot.get('base_sha')!=(live.get('base') or {}).get('sha'):return {'state':'SKIPPED','code':'BASE_CHANGED'}
            current=json.loads(refreshed['snapshot'])
            if triage.digest(ci_refresh.code_evidence(current))==triage.digest(ci_refresh.code_evidence(snapshot)):
                # Keep code evidence and verdict immutable; fetch complete live CI,
                # rather than trusting the bounded check summary from collection.
                fresh_ci=approval.ci(self.github,repo,sha)
                evidence=dict(evidence,ci=fresh_ci)
                import problem_handoff
                from types import SimpleNamespace
                producer=SimpleNamespace(store=self.store)
                problem_handoff.observe_ci(producer,row,fresh_ci)
                problem_handoff.observe_recovery(producer,row,fresh_ci)
        proposed, reason = approval.proposed(result, snapshot, evidence)
        if proposed=='APPROVE' and evidence and 'single_review' in evidence:
            import single_review
            if not single_review.require_read_coverage(self.tools.api,self.store,row,evidence):proposed,reason='COMMENT','DIFF_NOT_FULLY_READ'
        # A business policy can restrict publication, never bypass evidence/head/CI checks.
        import integration
        if self.store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_integration_policy'").fetchone():
            policy=self.store.db.execute('SELECT document FROM review_integration_policy WHERE event_id=?',(row['id'],)).fetchone()
            if policy and json.loads(policy['document']).get('publication')=='comment_only':
                proposed,reason='COMMENT','CONFIGURED_COMMENT_ONLY'
        action, gate = approval.live_gate(self.github,repo,sha,proposed,actor,live)
        if action != proposed:reason=gate
        with self.store.db:
            self.store.db.execute('INSERT OR REPLACE INTO github_review_policy VALUES(?,?,?,?)',(row['id'],proposed,action,reason))
        # Reconcile EVERY uncertain intent on this commit before considering a new action.
        pending = self.store.db.execute("""SELECT d.* FROM github_review_deliveries d JOIN events e ON e.id=d.event_id
            WHERE e.repo=? AND e.number=? AND d.commit_sha=? AND d.state='SUBMITTING'""",(repo,number,sha)).fetchall()
        for prior in pending:
            if actor != prior['author_id']:raise ValueError('Uncertain review belongs to another GitHub identity')
            found=self.find_review(path,prior['body'],sha,actor,prior['action'])
            if not found:raise ValueError('Earlier review outcome is uncertain; no automatic resubmission')
            receipt=self.record(prior['event_id'],prior['body'],sha,actor,found,prior['action'])
            if prior['action']==action:return receipt | {'replayed':True}
        prior = self.store.db.execute("""SELECT d.* FROM github_review_deliveries d JOIN events e ON e.id=d.event_id
            WHERE e.repo=? AND e.number=? AND d.commit_sha=? AND d.action=? AND d.state='PUBLISHED'
            ORDER BY e.id DESC LIMIT 1""",(repo,number,sha,action)).fetchone()
        if prior:return {'state':'PUBLISHED','review_id':prior['review_id'],'url':prior['url'],'action':action,'replayed':True}
        marker = '<!-- stream-agent-review:' + triage.digest([repo, number, row['event_key']]) + ' -->'
        body = '\n\n'.join(['## Stream Agent analysis', result['summary'],
            '### Evidence\n' + '\n'.join('- ' + x for x in result['evidence']),
            '### Recommended next steps\n' + '\n'.join('- ' + x for x in result['next_steps']),
            'Scope: bounded repository evidence; this is not a full code review or a claim that tests were run.',
            'Task: `' + str(row['task_id']) + '` · Commit: `' + sha + '`', marker])
        if 'review_verdict' in result:
            body = body.replace('Scope: bounded repository evidence; this is not a full code review or a claim that tests were run.', 'Scope: captured diff and GitHub check metadata only; no local tests were executed.')
            body += '\n\n### Review verdict: ' + result['review_verdict'] + '\n' + result['review_reason']
            body += '\n\nPublication: ' + action + ' (' + reason + ')'
            for finding in result['blocking_findings']:
                body += '\n- ' + finding['path'] + ':' + str(finding['line']) + ' [' + finding['side'] + '] ' + finding['message']
        if result['reply_draft']:
            body += '\n\n### Review details\n' + result['reply_draft']
        found=self.find_review(path,body,sha,actor,action)
        if found:return self.record(row['id'],body,sha,actor,found,action) | {'replayed':True}
        # Refresh head immediately before freezing a new outbound intent.
        current=self.github.request('GET',path)
        if current.get('state')!='open' or current.get('merged'):return {'state':'SKIPPED','code':'PR_CLOSED'}
        if (current.get('head') or {}).get('sha')!=sha:return {'state':'SKIPPED','code':'HEAD_CHANGED'}
        if evidence and evidence.get('base_sha') and 'all_nodes_completed' in evidence and evidence['base_sha']!=(current.get('base') or {}).get('sha'):
            return {'state':'SKIPPED','code':'BASE_CHANGED'}
        refreshed, _ = approval.live_gate(self.github,repo,sha,action,actor,current)
        if refreshed != action:return {'state':'SKIPPED','code':'REVIEW_ELIGIBILITY_CHANGED'}
        parameters={'repository':repo,'number':number,'commit_id':sha,'event':action,'body':body}
        tool_path,operation=self.tools.prepare(row,action,parameters)
        if operation['status']!='PREPARED':raise triage.AdapterError('DELIVERY_OUTCOME_REQUIRES_RECONCILIATION')
        with self.store.db:
            self.store.db.execute('INSERT INTO github_review_deliveries VALUES(?,?,?,?,?,?,NULL,NULL)',
                                  (row['id'],action,body,sha,actor,'SUBMITTING'))
            self.store.db.execute('INSERT OR REPLACE INTO github_reviews VALUES(?,?,?,?,?,NULL,NULL)',
                                  (row['id'],body,sha,actor,'SUBMITTING'))
        try:self.tools.start(tool_path)
        except triage.RemoteError as denied:
            if denied.status in (400,401,403):
                # A known pre-write rejection is not an uncertain GitHub effect.
                with self.store.db:
                    self.store.db.execute("DELETE FROM github_review_deliveries WHERE event_id=? AND action=? AND state='SUBMITTING'",(row['id'],action))
                    self.store.db.execute("DELETE FROM github_reviews WHERE event_id=? AND state='SUBMITTING'",(row['id'],))
            raise
        review=self.github.request('POST',path+'/reviews',{'commit_id':sha,'event':action,'body':body})
        if review.get('state')!=approval.STATES[action] or review.get('commit_id')!=sha or (review.get('user') or {}).get('id')!=actor:
            raise ValueError('Unexpected review receipt; reconcile before further publication')
        self.tools.receipt(tool_path,review)
        return self.record(row['id'], body, sha, actor, review, action)

    def find_review(self, path, body, sha, actor, action="COMMENT"):
        for page in range(1, 101):
            reviews = self.github.request('GET', path + f'/reviews?per_page=100&page={page}')
            if not isinstance(reviews, list):
                raise ValueError('Invalid GitHub reviews response')
            for review in reviews:
                if (review.get('body') == body and review.get('commit_id') == sha
                        and (review.get('user') or {}).get('id') == actor and review.get('state') == approval.STATES[action]):
                    return review
            if len(reviews) < 100:
                break
        else:
            raise ValueError('Review reconciliation budget exceeded; no write attempted')
        return None

    def reconcile_closed(self, repo, number):
        # A closed/merged PR still permits receipt lookup; never POST a new Review here.
        pending=self.store.db.execute("SELECT d.* FROM github_review_deliveries d JOIN events e ON e.id=d.event_id WHERE e.repo=? AND e.number=? AND d.state='SUBMITTING'",(repo,number)).fetchall()
        if not pending:return True
        actor=self.github.request('GET','/user')['id']
        for prior in pending:
            if prior['author_id']!=actor:return False
            found=self.find_review(f'/repos/{repo}/pulls/{number}',prior['body'],prior['commit_sha'],actor,prior['action'])
            if not found:return False
            self.record(prior['event_id'],prior['body'],prior['commit_sha'],actor,found,prior['action'])
        return True

    def local_receipt(self, repo, number, event_id):
        # A receipt is authoritative only for this immutable event/head. Unknown
        # effects on ANY event of this PR must still take the reconciliation path.
        pending=self.store.db.execute("SELECT 1 FROM github_review_deliveries d JOIN events e ON e.id=d.event_id WHERE e.repo=? AND e.number=? AND d.state='SUBMITTING' LIMIT 1",(repo,number)).fetchone()
        if pending:return None
        import ci_refresh
        if ci_refresh.pending(self.store,event_id):return None
        row=self.store.db.execute("SELECT payload,state FROM events WHERE id=?",(event_id,)).fetchone()
        if not row or row['state']!='DONE':return None
        sha=json.loads(row['payload']).get('head_sha')
        prior=self.store.db.execute("SELECT * FROM github_review_deliveries WHERE event_id=? AND commit_sha=? AND state='PUBLISHED' AND review_id IS NOT NULL AND url IS NOT NULL ORDER BY action LIMIT 1",(event_id,sha)).fetchone()
        if not prior:return None
        return {'state':'PUBLISHED','review_id':prior['review_id'],'url':prior['url'],'action':prior['action'],'replayed':True,'source':'LOCAL_RECEIPT','number':number}

    def publish_one(self, repo, number, expected_event=None):
        latest = self.store.db.execute('SELECT * FROM events WHERE repo=? AND number=? ORDER BY id DESC LIMIT 1', (repo, number)).fetchone()
        if expected_event is not None and (not latest or latest['id'] != expected_event):
            return {'state': 'SKIPPED', 'code': 'EVENT_SUPERSEDED', 'number': number}
        try:
            skipped=self.publication_skip(latest)
            if skipped:return skipped|{'number':number}
            receipt=self.local_receipt(repo,number,latest['id']) if latest else None
            if receipt:return receipt
            import ci_refresh
            refresh=ci_refresh.pending(self.store,latest['id']) if latest else None
            result = self.publish(repo, number) | {'number': number}
            if refresh and result.get('state')=='PUBLISHED':ci_refresh.evaluated(self.store,latest['id'],refresh['fingerprint'])
            if self.refresh_on_change and result.get('code') in ('HEAD_CHANGED','BASE_CHANGED'):
                ignored = {r['review_id']:r['author_id'] for r in self.store.db.execute("SELECT review_id,author_id FROM github_review_deliveries WHERE state='PUBLISHED'")}
                collector = triage.GitHub(self.github, ignored_reviews=ignored)
                snapshot = collector.snapshot(repo, collector.get(f'/repos/{repo}/issues/{number}'))
                self.store.enqueue(snapshot)
                self.store.reanalyze(repo, number, 'review-current-head-'+triage.digest([snapshot['head_sha'],snapshot.get('base_sha')])[:40],
                                     'Refresh analysis for the observed current GitHub head before automatic Review publication. Preserve uncertainty and never claim unverified actions.')
                result = {'number': number, 'state': 'REANALYSIS_QUEUED', 'code': 'HEAD_CHANGED'}
            return result
        except (ValueError, RuntimeError) as error:
            if getattr(error,'code',None) in ('DELIVERY_TOOL_NOT_AUTHORIZED', 'AGENT_PERMISSION_DENIED', 'AGENT_PERMISSION_SNAPSHOT_MISSING', 'DELIVERY_PERMISSION_MAPPING_MISSING','DELIVERY_TOOL_AUTHORITY_REVOKED','DELIVERY_TOOL_UNREGISTERED','DELIVERY_TOOL_CONTRACT_CHANGED','SCOPE_DENIED'):
                return {'number':number,'state':'ADVICE_ONLY','code':'DELIVERY_TOOL_NOT_AUTHORIZED'}
            code = error.code if isinstance(error, (triage.RemoteError, triage.AdapterError)) else 'REVIEW_CHECK_REQUIRED'
            if latest:
                import problem_handoff
                from types import SimpleNamespace
                source=self.store.db.execute('SELECT * FROM events WHERE id=?',(latest['id'],)).fetchone()
                if source:problem_handoff.observe_error(SimpleNamespace(store=self.store),source,code)
            return {'number': number, 'state': 'OPERATOR_REQUIRED', 'error_code': code,
                    'retry_after': error.retry_after if isinstance(error, triage.RemoteError) else None}

    def record(self, event_id, body, sha, actor, review, action="COMMENT"):
        self.tools.reconciled(event_id,action,review)
        with self.store.db:
            self.store.db.execute('INSERT OR REPLACE INTO github_review_deliveries VALUES(?,?,?,?,?,?,?,?)',
                                  (event_id,action,body,sha,actor,'PUBLISHED',review['id'],review.get('html_url')))
            self.store.db.execute('INSERT OR REPLACE INTO github_reviews VALUES(?,?,?,?,?,?,?)',
                                  (event_id, body, sha, actor, 'PUBLISHED', review['id'], review.get('html_url')))
        return {'state': 'PUBLISHED', 'review_id': review['id'], 'url': review.get('html_url'), 'action': action}


def scan_numbers(store, repo, limit):
    """Durable round-robin cursor: a slow repository cannot starve its tail."""
    import ci_refresh
    ci_refresh.initialize(store)
    with store.db:
        store.db.execute('CREATE TABLE IF NOT EXISTS review_scan_cursor(repo TEXT PRIMARY KEY,last_number INTEGER NOT NULL)')
    cursor=store.db.execute('SELECT last_number FROM review_scan_cursor WHERE repo=?',(repo,)).fetchone()
    after=cursor[0] if cursor else 0
    rows=store.db.execute("""SELECT i.number FROM items i WHERE i.repo=? AND i.kind='PR'
        AND (SELECT state FROM events e WHERE e.repo=i.repo AND e.number=i.number ORDER BY id DESC LIMIT 1)='DONE'
        AND (NOT EXISTS (SELECT 1 FROM github_review_deliveries d JOIN events e ON e.id=d.event_id
            WHERE e.id=(SELECT MAX(x.id) FROM events x WHERE x.repo=i.repo AND x.number=i.number)
            AND d.state='PUBLISHED' AND d.review_id IS NOT NULL AND d.url IS NOT NULL
            AND d.commit_sha=json_extract(e.payload,'$.head_sha'))
          OR EXISTS (SELECT 1 FROM review_ci_refresh c WHERE c.event_id=(SELECT MAX(x.id) FROM events x WHERE x.repo=i.repo AND x.number=i.number) AND (c.evaluated_fingerprint IS NULL OR c.evaluated_fingerprint!=c.fingerprint))
          OR EXISTS (SELECT 1 FROM github_review_deliveries d JOIN events e ON e.id=d.event_id
            WHERE e.repo=i.repo AND e.number=i.number AND d.state='SUBMITTING'))
        ORDER BY CASE WHEN i.number>? THEN 0 ELSE 1 END,i.number LIMIT ?""",(repo,after,limit)).fetchall()
    return [r[0] for r in rows]


def advance_scan(store,repo,number):
    with store.db:
        store.db.execute('INSERT INTO review_scan_cursor VALUES(?,?) ON CONFLICT(repo) DO UPDATE SET last_number=excluded.last_number',(repo,number))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--db', default='data/repo-triage/inbox.sqlite')
    parser.add_argument('--env-file')
    parser.add_argument('--scan-limit',type=int,choices=range(1,101),default=5)
    parser.add_argument('--repo', required=True, type=triage.repository)
    parser.add_argument('--number', type=int, help='Omit to publish latest completed PRs in this repository')
    args = parser.parse_args()
    if args.number is not None and args.number < 1:
        raise ValueError('Positive PR number required')
    triage.load_environment(args.env_file)
    with contextlib.closing(triage.Store(args.db)) as store:
        from delivery_tools import Tools
        publisher = Publisher(store, github_from_env(), refresh_on_change=args.number is None,tools=Tools(store,triage.api_from_env()))
        numbers = [args.number] if args.number else scan_numbers(store,args.repo,args.scan_limit)
        outcomes = []
        scan_deadline=time.monotonic()+60
        for number in numbers:
            row = store.db.execute('SELECT state FROM events WHERE repo=? AND number=? ORDER BY id DESC LIMIT 1', (args.repo, number)).fetchone()
            if not args.number and (not row or row['state'] != 'DONE'):
                continue
            if not args.number:
                if time.monotonic()>=scan_deadline:break
                # Advance before remote I/O, so even a killed child cannot starve the tail.
                advance_scan(store,args.repo,number)
            outcome = publisher.publish_one(args.repo, number)
            outcomes.append(outcome)
            # One stale/closed PR or uncertain receipt must not starve unrelated reviews.
            if outcome.get('retry_after'):
                break
        print(triage.encoded(outcomes))
        return 2 if any(x['state'] == 'OPERATOR_REQUIRED' for x in outcomes) else 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, RuntimeError, OSError, sqlite3.Error) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
