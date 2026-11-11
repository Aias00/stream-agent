"""Business-owned, opt-in public Git mirror maintenance; the platform remains a local reader."""
import fcntl
import os
from pathlib import Path
import re
import subprocess
import signal
import uuid
import threading
import time
import triage


def binding(value):
    repo, separator, path = value.partition('=')
    if not separator or not Path(path).is_absolute():
        raise ValueError('Expected OWNER/REPOSITORY=/absolute/bare/cache.git')
    return triage.repository(repo), str(Path(path))


def ensure(repo, cache, versions, timeout=None):
    if timeout is None:
        from backpressure import number
        timeout=number('REPO_TRIAGE_SOURCE_FETCH_SECONDS',90,1,300)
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
        # A timed-out git process can leave git-remote-https/index-pack behind.
        # Own the process group and reap it before releasing the mirror lock.
        shallow_lock=path/'shallow.lock'
        existed=shallow_lock.exists()
        try:return run_git(base+args,env,remaining)
        except BaseException as error:
            # The entire owned process group has been reaped. Preserve a lock that
            # predates this command; quarantine only a lock created by this fetch.
            if (getattr(error,'code',None)=='SOURCE_FETCH_TIMEOUT' or isinstance(error,(KeyboardInterrupt,SystemExit))) and args[0]=='fetch' and not existed and shallow_lock.exists():
                shallow_lock.replace(path/('stream-agent-aborted-'+uuid.uuid4().hex+'.lock'))
            raise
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


def run_git(command, env, timeout):
    child=subprocess.Popen(command,env=env,stdout=subprocess.PIPE,stderr=subprocess.PIPE,start_new_session=True)
    previous=None
    if threading.current_thread() is threading.main_thread():
        previous=signal.getsignal(signal.SIGTERM)
        def terminate(signum,frame):raise KeyboardInterrupt("source process terminated")
        signal.signal(signal.SIGTERM,terminate)
    try:
        stdout,stderr=child.communicate(timeout=timeout)
        return subprocess.CompletedProcess(command,child.returncode,stdout,stderr)
    except BaseException as error:
        try:os.killpg(child.pid,signal.SIGKILL)
        except ProcessLookupError:pass
        child.communicate()
        if isinstance(error,subprocess.TimeoutExpired):raise triage.AdapterError('SOURCE_FETCH_TIMEOUT') from None
        raise
    finally:
        if previous is not None:signal.signal(signal.SIGTERM,previous)


def defer_busy(store,event_id,attempts,now=None):
    """Mirror contention is resource waiting, not an execution failure attempt."""
    now=time.time() if now is None else now
    with store.db:
        store.db.execute('INSERT OR REPLACE INTO event_processing VALUES(?,?,?,?)',(event_id,attempts,now+15,'SOURCE_CACHE_BUSY'))
