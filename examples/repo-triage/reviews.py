#!/usr/bin/env python3
"""Publish validated PR recommendations as commit-bound GitHub COMMENT reviews."""
import argparse
import contextlib
import json
import os
import re
import subprocess
import sys
import sqlite3
import triage


def github_from_env():
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    if not token:
        value = subprocess.run(['gh', 'auth', 'token', '--hostname', 'github.com'], capture_output=True, text=True, timeout=10)
        if value.returncode:
            raise ValueError('Configure a GitHub credential with Pull requests: write permission')
        token = value.stdout.strip()
    return triage.Http('https://api.github.com', {'Authorization': 'Bearer ' + token, 'X-GitHub-Api-Version': '2026-03-10'})


class Publisher:
    def __init__(self, store, github):
        self.store, self.github = store, github
        with store.db:
            store.db.execute('''CREATE TABLE IF NOT EXISTS github_reviews(
                event_id INTEGER PRIMARY KEY REFERENCES events(id), body TEXT NOT NULL,
                commit_sha TEXT NOT NULL, author_id INTEGER NOT NULL, state TEXT NOT NULL,
                review_id INTEGER, url TEXT)''')

    def publish(self, repo, number):
        row = self.store.db.execute('''SELECT * FROM events WHERE repo=? AND number=?
            ORDER BY id DESC LIMIT 1''', (repo, number)).fetchone()
        if not row or row['state'] != 'DONE' or not row['result']:
            raise ValueError('Latest event must have a validated completed recommendation')
        snapshot = json.loads(row['payload'])
        result = triage.validate_result(json.loads(row['result']))
        sha = snapshot.get('head_sha', '')
        if snapshot['kind'] != 'PR' or not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}', sha):
            raise ValueError('A PR with immutable head SHA is required')
        if result['decision'] != 'RECOMMENDATION':
            raise ValueError('Clarifications are not publishable recommendations')
        prior = self.store.db.execute('''SELECT r.* FROM github_reviews r JOIN events e ON e.id=r.event_id
            WHERE e.repo=? AND e.number=? AND r.commit_sha=? ORDER BY e.id DESC LIMIT 1''', (repo, number, sha)).fetchone()
        if prior and prior['state'] == 'PUBLISHED':
            return {'state': 'PUBLISHED', 'review_id': prior['review_id'], 'url': prior['url'], 'replayed': True}
        if prior and prior['event_id'] != row['id']:
            raise ValueError('Earlier review for this commit is uncertain; reconcile that event first')
        marker = '<!-- stream-agent-review:' + triage.digest([repo, number, row['event_key']]) + ' -->'
        body = '\n\n'.join(['## Stream Agent analysis', result['summary'],
            '### Evidence\n' + '\n'.join('- ' + x for x in result['evidence']),
            '### Recommended next steps\n' + '\n'.join('- ' + x for x in result['next_steps']),
            'Scope: bounded repository evidence; this is not a full code review or a claim that tests were run.',
            'Task: `' + str(row['task_id']) + '` · Commit: `' + sha + '`', marker])
        saved = self.store.db.execute('SELECT * FROM github_reviews WHERE event_id=?', (row['id'],)).fetchone()
        if saved and saved['state'] == 'PUBLISHED':
            return {'state': 'PUBLISHED', 'review_id': saved['review_id'], 'url': saved['url'], 'replayed': True}
        actor = self.github.request('GET', '/user')['id']
        if saved and (saved['body'] != body or saved['commit_sha'] != sha or saved['author_id'] != actor):
            raise ValueError('Review intent or GitHub identity changed; operator reconciliation required')
        path = f'/repos/{repo}/pulls/{number}'
        # Reconcile before creating; an uncertain POST is never blindly repeated.
        for page in range(1, 101):
            reviews = self.github.request('GET', path + f'/reviews?per_page=100&page={page}')
            if not isinstance(reviews, list):
                raise ValueError('Invalid GitHub reviews response')
            for review in reviews:
                if (review.get('body') == body and review.get('commit_id') == sha
                        and (review.get('user') or {}).get('id') == actor and review.get('state') == 'COMMENTED'):
                    return self.record(row['id'], body, sha, actor, review)
            if len(reviews) < 100:
                break
        else:
            raise ValueError('Review reconciliation budget exceeded; no write attempted')
        if saved:
            raise ValueError('Prior submission outcome is uncertain; no automatic resubmission')
        live = self.github.request('GET', path)
        if live.get('state') != 'open' or live.get('merged') or (live.get('head') or {}).get('sha') != sha:
            raise ValueError('PR closed or head changed; collect and analyze the current version first')
        with self.store.db:
            self.store.db.execute('INSERT INTO github_reviews VALUES(?,?,?,?,?,NULL,NULL)',
                                  (row['id'], body, sha, actor, 'SUBMITTING'))
        review = self.github.request('POST', path + '/reviews', {'commit_id': sha, 'event': 'COMMENT', 'body': body})
        if review.get('state') != 'COMMENTED' or review.get('commit_id') != sha:
            raise ValueError('Unexpected review receipt; reconcile before further publication')
        return self.record(row['id'], body, sha, actor, review)

    def record(self, event_id, body, sha, actor, review):
        with self.store.db:
            self.store.db.execute('INSERT OR REPLACE INTO github_reviews VALUES(?,?,?,?,?,?,?)',
                                  (event_id, body, sha, actor, 'PUBLISHED', review['id'], review.get('html_url')))
        return {'state': 'PUBLISHED', 'review_id': review['id'], 'url': review.get('html_url')}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--db', default='data/repo-triage/inbox.sqlite')
    parser.add_argument('--env-file')
    parser.add_argument('--repo', required=True, type=triage.repository)
    parser.add_argument('--number', type=int, help='Omit to publish latest completed PRs in this repository')
    args = parser.parse_args()
    if args.number is not None and args.number < 1:
        raise ValueError('Positive PR number required')
    triage.load_environment(args.env_file)
    with contextlib.closing(triage.Store(args.db)) as store:
        publisher = Publisher(store, github_from_env())
        numbers = [args.number] if args.number else [r[0] for r in store.db.execute("SELECT number FROM items WHERE repo=? AND kind='PR'", (args.repo,))]
        outcomes = []
        for number in numbers:
            row = store.db.execute('SELECT state FROM events WHERE repo=? AND number=? ORDER BY id DESC LIMIT 1', (args.repo, number)).fetchone()
            if not args.number and (not row or row['state'] != 'DONE'):
                continue
            try:
                outcomes.append(publisher.publish(args.repo, number) | {'number': number})
            except (ValueError, RuntimeError) as error:
                outcomes.append({'number': number, 'state': 'OPERATOR_REQUIRED', 'error': str(error)})
                break
        print(triage.encoded(outcomes))
        return 2 if any(x['state'] == 'OPERATOR_REQUIRED' for x in outcomes) else 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, RuntimeError, OSError, sqlite3.Error) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
