"""Evidence and deterministic publication gates for explicit PR review verdicts."""
import hashlib
import json
import re
import triage

MAX_EVIDENCE = 7000
VERDICTS = {'PASS', 'NEEDS_CHANGES', 'INCONCLUSIVE'}
STATES = {'COMMENT':'COMMENTED', 'APPROVE':'APPROVED', 'REQUEST_CHANGES':'CHANGES_REQUESTED'}


def ci(github, repo, sha):
    try:
        value = github.request('GET', f'/repos/{repo}/commits/{sha}/check-runs?per_page=100&page=1')
        checks = value.get('check_runs', [])
        status = github.request('GET', f'/repos/{repo}/commits/{sha}/status?per_page=100&page=1')
        contexts = status.get('statuses', [])
        complete = (isinstance(checks, list) and isinstance(contexts, list)
                    and value.get('total_count', len(checks)) <= len(checks)
                    and status.get('total_count', len(contexts)) <= len(contexts))
        passed = complete and bool(checks or contexts) and (
            all(x.get('status') == 'completed' and x.get('conclusion') in ('success','neutral','skipped') for x in checks)
            and all(x.get('state') == 'success' for x in contexts)
            and (any(x.get('conclusion') == 'success' for x in checks) or bool(contexts)))
        failed=[]
        for check in checks:
            if check.get('status')!='completed' or check.get('conclusion') not in ('failure','timed_out','action_required','startup_failure'):continue
            match=re.fullmatch(r'https://github.com/'+re.escape(repo)+r'/actions/runs/([0-9]+)(?:/.*)?',check.get('details_url') or '')
            if not match:continue
            run_id=int(match[1])
            try:run=github.request('GET',f'/repos/{repo}/actions/runs/{run_id}')
            except (triage.RemoteError,triage.AdapterError):continue
            if run.get('head_sha')!=sha or type(run.get('run_attempt')) is not int or run.get('status')!='completed' or run.get('conclusion') not in ('failure','timed_out','action_required','startup_failure'):continue
            failed.append({'run_id':run_id,'run_attempt':run['run_attempt'],'head_sha':sha,'name':triage.clip(check.get('name'),80),'conclusion':check.get('conclusion')})
            if len(failed)>=8:break
        return {'failed_checks':failed,'passed': bool(passed), 'complete': bool(complete), 'check_count': len(checks),
                'status_count': len(contexts), 'checks': [{'name':triage.clip(x.get('name'),80), 'status':x.get('status'), 'conclusion':x.get('conclusion')} for x in checks[:8]],
                'legacy_state': status.get('state')}
    except (triage.RemoteError, triage.AdapterError):
        return {'passed': False, 'complete': False, 'reason': 'CI_UNAVAILABLE'}


def complete_patch(file):
    patch = file.get('patch')
    if not isinstance(patch, str) or not patch or not patch.startswith('@@'):
        return False
    return (sum(line.startswith('+') for line in patch.splitlines()) == file.get('additions')
            and sum(line.startswith('-') for line in patch.splitlines()) == file.get('deletions'))


def document(github, snapshot):
    repo, number, sha = snapshot['repository'], snapshot['number'], snapshot['head_sha']
    live = github.request('GET', f'/repos/{repo}/pulls/{number}')
    matches = (live.get('head') or {}).get('sha') == sha
    raw = github.request('GET', f'/repos/{repo}/pulls/{number}/files?per_page=100&page=1') if matches else []
    if not isinstance(raw, list):raise triage.AdapterError('REVIEW_EVIDENCE_INVALID')
    complete = bool(raw) and len(raw) == live.get('changed_files') and all(complete_patch(file) for file in raw)
    files = [{'path':x.get('filename'), 'previous_path':x.get('previous_filename'), 'status':x.get('status'),
              'patch':x.get('patch') or '', 'additions':x.get('additions'), 'deletions':x.get('deletions')} for x in raw]
    if not matches:
        files = [{'path':x.get('path'), 'patch':x.get('patch') or ''} for x in snapshot.get('files', [])]
    result = {'repository':repo, 'number':number, 'head_sha':sha, 'base_sha':snapshot.get('base_sha'),
              'title':snapshot['title'], 'description':triage.clip(snapshot.get('body'),800),
              'complete_diff':complete, 'files':files, 'ci':ci(github,repo,sha),
              'coverage':['Captured diff and GitHub-reported checks only; no local tests were executed.']}
    if not matches:result['coverage'].append('HEAD_CHANGED: no current-version patches were mixed into the older snapshot.')
    if not complete:result['coverage'].append('Full changed-file coverage is unavailable; approval is not allowed.')
    # This is the encoded attachment budget, not a silent truncation marked complete.
    if len(triage.encoded({'text':triage.encoded(result)}).encode('utf-16-le'))//2 > MAX_EVIDENCE:
        result['complete_diff']=False
        result['coverage'].append('DIFF_BUDGET_EXCEEDED: only selected excerpts follow; approval is not allowed.')
        result['description']=triage.clip(result['description'],400)
        result['files']=[dict(x, path=triage.clip(x.get('path'),200), patch=triage.clip(x.get('patch'),300)) for x in files[:5]]
    if len(triage.encoded({'text':triage.encoded(result)}).encode('utf-16-le'))//2 > MAX_EVIDENCE:
        result['files']=[];result['ci']['checks']=[]
    return result


def frozen_document(store, row):
    operation=store.db.execute('SELECT body,receipt FROM operations WHERE op_key=?',(row['event_key']+'.review-evidence',)).fetchone()
    if not operation or not operation['receipt']:return None
    body=json.loads(operation['body']);receipt=json.loads(operation['receipt'])
    text=body.get('text','')
    if receipt.get('sha256') != hashlib.sha256(text.encode()).hexdigest():return None
    evidence=json.loads(text)
    if 'single_review' in evidence:
        import single_review
        return single_review.verified(store,row,evidence)
    return evidence


def finding_in_diff(finding, evidence):
    for file in evidence.get('files',[]):
        if file.get('path') != finding['path']:continue
        old=new=None
        for line in file.get('patch','').splitlines():
            match=re.match(r'^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@',line)
            if match:old,new=map(int,match.groups());continue
            if old is None or line.startswith('\\'):continue
            positions=[]
            if line.startswith('+'):positions=[('RIGHT',new)];new+=1
            elif line.startswith('-'):positions=[('LEFT',old)];old+=1
            elif line.startswith(' '):positions=[('LEFT',old),('RIGHT',new)];old+=1;new+=1
            if (finding['side'],finding['line']) in positions:return True
    return False


def proposed(result, snapshot, evidence):
    verdict=result.get('review_verdict')
    if verdict is None:return 'COMMENT','LEGACY_RECOMMENDATION'
    if not evidence or evidence.get('head_sha') != snapshot.get('head_sha') or result.get('reviewed_head') != snapshot.get('head_sha'):
        return 'COMMENT','REVIEW_EVIDENCE_MISSING'
    if verdict == 'PASS':
        if result['blocking_findings']:return 'COMMENT','BLOCKING_FINDINGS_PRESENT'
        if evidence.get('all_parts_passed') is False or evidence.get('all_nodes_completed') is False:return 'COMMENT','PARTITION_REVIEW_NOT_PASSED'
        if not evidence.get('complete_diff'):return 'COMMENT','INCOMPLETE_DIFF'
        if not evidence.get('ci',{}).get('passed'):return 'COMMENT','CI_NOT_PASSED'
        return 'APPROVE','EXPLICIT_PASS'
    if verdict == 'NEEDS_CHANGES':
        findings=result['blocking_findings']
        if not findings or not all(finding_in_diff(f,evidence) for f in findings):return 'COMMENT','FINDING_NOT_VERIFIED'
        return 'REQUEST_CHANGES','VERIFIED_BLOCKING_FINDINGS'
    return 'COMMENT','INCONCLUSIVE_REVIEW'


def live_gate(github, repo, sha, action, actor, live):
    if action == 'COMMENT':return action,'COMMENT_ONLY'
    if (live.get('user') or {}).get('id') == actor:return 'COMMENT','SELF_REVIEW_NOT_ALLOWED'
    if live.get('draft'):return 'COMMENT','DRAFT_PR'
    if action == 'APPROVE':
        if live.get('mergeable') is not True:return 'COMMENT','MERGEABILITY_NOT_CONFIRMED'
        if not ci(github,repo,sha).get('passed'):return 'COMMENT','CI_NOT_PASSED'
    return action,'ELIGIBLE'


def validate(result):
    if result['review_verdict'] not in VERDICTS:
        raise ValueError('Invalid review verdict')
    if not isinstance(result['review_reason'],str) or not result['review_reason'].strip():
        raise ValueError('Invalid review reason')
    if not isinstance(result['reviewed_head'],str) or (result['reviewed_head'] and not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}',result['reviewed_head'])):
        raise ValueError('Invalid reviewed head')
    findings=result['blocking_findings']
    if not isinstance(findings,list) or len(findings)>4:raise ValueError('Invalid findings')
    for f in findings:
        if not isinstance(f,dict) or set(f)!={'path','line','side','severity','message'}:raise ValueError('Invalid finding')
        if type(f['line']) is not int or f['line']<1 or f['side'] not in ('LEFT','RIGHT') or f['severity'] not in ('HIGH','CRITICAL'):raise ValueError('Invalid finding location')
        if any(not isinstance(f[k],str) or not f[k].strip() for k in ('path','message')):raise ValueError('Invalid finding text')
    if result['review_verdict']=='PASS' and (findings or result['decision']!='RECOMMENDATION'):raise ValueError('Contradictory passing review')
    if result['review_verdict']=='NEEDS_CHANGES' and not findings:raise ValueError('Blocking findings required')
