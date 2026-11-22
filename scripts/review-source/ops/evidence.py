#!/usr/bin/env python3
"""Shared data parsing only. Acceptance predicates live in independent verifiers."""
import hashlib
import json
import os
import pathlib
import subprocess

HERE = pathlib.Path(__file__).resolve().parent
# Code and receipts have different lifetimes. Relocation never imports old evidence.
ROOT = next(p for p in HERE.parents if (p / 'pom.xml').is_file() and (p / 'src').is_dir())
DATA = pathlib.Path(os.environ.get('REVIEW_OPS_EVIDENCE_DIR', ROOT / 'target/review-source-ops')).resolve()
BASE = 'c10b354c397616b9340a89f6f270bdb6f0af3c48'
FROZEN = DATA / 'frozen'
JDK = pathlib.Path('/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    return hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest()


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def read(path):
    return json.loads(pathlib.Path(path).read_text())


def save(path, value):
    pathlib.Path(path).write_text(json.dumps(value, indent=2, sort_keys=True) + '\n')


def git(*args):
    return subprocess.check_output(['git', '-C', str(ROOT), *args], text=True).strip()


def input_files():
    paths = [ROOT / 'pom.xml']
    for folder in ('src', 'build', 'scripts'):
        paths.extend(p for p in (ROOT / folder).rglob('*') if p.is_file()
                     and '__pycache__' not in p.parts and p.suffix != '.pyc'
                     and p.name not in {'candidate.json', 'actual-proof.json', 'review-report.json'})
    return {str(p.relative_to(ROOT)): sha(p) for p in sorted(set(paths))}


def changed_java():
    paths = set(git('diff', '--name-only', BASE).splitlines()
                + git('ls-files', '--others', '--exclude-standard').splitlines())
    return sorted(str(ROOT / p) for p in paths if p.startswith('src/') and p.endswith('.java'))


def run(argv, log, cwd=ROOT, timeout=600):
    import datetime
    began = datetime.datetime.now(datetime.timezone.utc).isoformat()
    env = dict(os.environ, JAVA_HOME=str(JDK))
    for name in list(env):
        if name.startswith(('MYSQL_TEST_', 'VITE_', 'AGENT_', 'SPRING_')):
            env.pop(name)
    with pathlib.Path(log).open('wb') as output:
        result = subprocess.run(list(map(str, argv)), cwd=cwd, env=env, stdout=output,
                                stderr=subprocess.STDOUT, timeout=timeout)
    receipt = {'argv': list(map(str, argv)), 'cwd': str(cwd), 'java_home': str(JDK),
               'started_at': began, 'exit_code': result.returncode,
               'log': str(log), 'log_sha256': sha(log)}
    save(str(log) + '.receipt.json', receipt)
    require(result.returncode == 0, 'command failed: ' + str(log))
    return receipt


def bound_file(pin):
    path = pathlib.Path(pin['path'])
    if not path.is_absolute():
        path = ROOT / path
    require(path.is_file() and not path.is_symlink(), 'missing/nonregular evidence: ' + str(path))
    require(sha(path) == pin['sha256'], 'evidence hash mismatch: ' + str(path))
    return path


def pin(path):
    return {'path': str(path), 'sha256': sha(path)}
