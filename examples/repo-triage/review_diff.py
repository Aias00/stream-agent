"""Recover omitted GitHub text patches from immutable Git objects in an operator-bound cache."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import triage
import sources
import approval

MAX_PATCH_BYTES = 8 * 1024 * 1024


def recover(github, repo, cache, base, head, files):
    missing=[f for f in files if not approval.complete_patch(f) and f.get('status') in ('added','modified','removed')]
    if not missing:return files
    sources.ensure(repo,cache,[base,head])
    env={**os.environ,'GIT_TERMINAL_PROMPT':'0','GIT_CONFIG_NOSYSTEM':'1','GIT_CONFIG_GLOBAL':os.devnull}
    command=['git','--literal-pathspecs','-c','core.hooksPath='+os.devnull,'--git-dir='+str(Path(cache))]
    def run(args,limit=MAX_PATCH_BYTES):
        with tempfile.TemporaryFile() as output:
            try:r=subprocess.run(command+args,env=env,stdout=output,stderr=subprocess.DEVNULL,timeout=20)
            except (OSError,subprocess.TimeoutExpired):raise triage.AdapterError('REVIEW_DIFF_RECOVERY_UNAVAILABLE') from None
            output.seek(0);data=output.read(limit+1)
        if r.returncode:raise triage.AdapterError('REVIEW_DIFF_RECOVERY_UNAVAILABLE')
        if len(data)>limit:raise triage.AdapterError('REVIEW_DIFF_RECOVERY_LIMIT')
        return data
    try:
        if run(['rev-parse','--is-shallow-repository'],16).strip()==b'true':
            raise triage.AdapterError('REVIEW_DIFF_RECOVERY_UNAVAILABLE')
        merge_base=run(['merge-base','--all',base,head],256).decode().strip()
    except triage.AdapterError:
        # Shallow mirrors often lack ancestry. Resolve GitHub's merge base at exact commits,
        # then fetch only that immutable object; comparing base-tip to head would be wrong.
        comparison=github.request('GET',f'/repos/{repo}/compare/{base}...{head}?per_page=1')
        merge_base=(comparison.get('merge_base_commit') or {}).get('sha')
        if not isinstance(merge_base,str) or not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}',merge_base):
            raise triage.AdapterError('REVIEW_DIFF_RECOVERY_UNAVAILABLE')
        sources.ensure(repo,cache,[merge_base])
    if not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}',merge_base):
        raise triage.AdapterError('REVIEW_DIFF_RECOVERY_UNAVAILABLE')
    recovered=[]
    for file in files:
        if file not in missing:recovered.append(file);continue
        path=file.get('filename')
        if not isinstance(path,str) or not path or '\x00' in path or path.startswith('/') or '..' in path.split('/'):
            raise triage.AdapterError('REVIEW_EVIDENCE_INVALID')
        raw=run(['diff','--no-ext-diff','--no-textconv','--no-renames','--no-color','--unified=3',merge_base,head,'--',path])
        try:patch=raw.decode('utf-8')
        except UnicodeDecodeError:recovered.append(file);continue # Binary/non-UTF-8 is not falsely covered.
        start=re.search(r'^@@ ',patch,re.MULTILINE)
        if start is None:recovered.append(file);continue
        patch=patch[start.start():]
        # Diff algorithms can choose different edit counts for the same full immutable files.
        # Preserve GitHub's counts as provenance; the recovered patch owns its own counts.
        recovered.append(file|{'patch':patch,'github_additions':file.get('additions'),'github_deletions':file.get('deletions'),
            'additions':sum(x.startswith('+') for x in patch.splitlines()),'deletions':sum(x.startswith('-') for x in patch.splitlines()),
            'patch_source':'immutable_git_diff','diff_base_sha':merge_base})
    return recovered
