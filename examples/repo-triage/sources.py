"""Business-owned, opt-in public Git mirror maintenance; the platform remains a local reader."""
import fcntl
import os
from pathlib import Path
import re
import subprocess
import time
import triage


def binding(value):
    repo, separator, path = value.partition('=')
    if not separator or not Path(path).is_absolute():
        raise ValueError('Expected OWNER/REPOSITORY=/absolute/bare/cache.git')
    return triage.repository(repo), str(Path(path))


def ensure(repo, cache, versions, timeout=45):
    try:
        return _ensure(repo, cache, versions, timeout)
    except OSError:
        raise triage.AdapterError('SOURCE_CACHE_UNAVAILABLE') from None


def _ensure(repo, cache, versions, timeout=45):
    repo=triage.repository(repo)
    if not versions or any(not isinstance(v,str) or not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}',v) for v in versions):
        raise ValueError('Immutable Git commit IDs required')
    path=Path(cache)
    if not path.is_absolute() or path.is_symlink() or not path.is_dir():
        raise triage.AdapterError('SOURCE_CACHE_UNAVAILABLE')
    deadline=time.monotonic()+timeout
    env={**os.environ,'GIT_TERMINAL_PROMPT':'0','GIT_CONFIG_NOSYSTEM':'1','GIT_CONFIG_GLOBAL':os.devnull}
    base=['git','-c','credential.helper=','-c','core.hooksPath='+os.devnull,
          '-c','protocol.file.allow=never','-c','protocol.ext.allow=never','-c','http.followRedirects=false','--git-dir='+str(path)]
    def run(args):
        remaining=deadline-time.monotonic()
        if remaining<=0:raise triage.AdapterError('SOURCE_FETCH_TIMEOUT')
        try:return subprocess.run(base+args,env=env,capture_output=True,timeout=remaining)
        except subprocess.TimeoutExpired:raise triage.AdapterError('SOURCE_FETCH_TIMEOUT') from None
    with (path/'stream-agent-fetch.lock').open('a') as lock:
        try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:raise triage.AdapterError('SOURCE_CACHE_BUSY') from None
        if run(['rev-parse','--is-bare-repository']).stdout.strip()!=b'true':
            raise triage.AdapterError('SOURCE_CACHE_NOT_BARE')
        for revision in dict.fromkeys(versions):
            if run(['cat-file','-e',revision+'^{commit}']).returncode==0:continue
            # The remote URL comes only from the operator's allowlisted repository, never task content.
            result=run(['fetch','--no-tags','--no-recurse-submodules','--depth=1','https://github.com/'+repo+'.git',revision])
            if result.returncode!=0:raise triage.AdapterError('SOURCE_FETCH_FAILED')
            if run(['cat-file','-e',revision+'^{commit}']).returncode!=0:
                raise triage.AdapterError('SOURCE_VERSION_UNAVAILABLE')
