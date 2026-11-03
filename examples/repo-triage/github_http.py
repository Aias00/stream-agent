"""Optional native GitHub transport; same REST API and credential, no secrets in argv/logs."""
import email.parser
import json
import os
import re
import shutil
import subprocess
import tempfile
import triage


class NativeGitHub(triage.Http):
    def __init__(self, token, executable):
        super().__init__('https://api.github.com', {'Authorization':'Bearer '+token,'X-GitHub-Api-Version':'2026-03-10'})
        self.token, self.executable = token, executable

    def _request(self, method, path, body=None, idem=None):
        if method not in ('GET','POST') or not path.startswith('/') or path.startswith('//'):
            raise ValueError('Relative GitHub GET/POST path required')
        command=[self.executable,'api','--hostname','github.com','--method',method,'--include',path,
                 '-H','Accept: application/vnd.github+json','-H','X-GitHub-Api-Version: 2026-03-10']
        data=None
        if body is not None:
            command+=['--input','-'];data=triage.encoded(body).encode()
        env={**os.environ,'GH_TOKEN':self.token,'GH_PROMPT_DISABLED':'1','NO_COLOR':'1'}
        env.pop('GH_DEBUG',None)
        # Spool bounded application responses to a private temporary file, never stdout logs.
        with tempfile.TemporaryFile() as output:
            try:
                result=subprocess.run(command,input=data,stdout=output,stderr=subprocess.DEVNULL,env=env,timeout=20)
            except (subprocess.TimeoutExpired,OSError):
                raise triage.AdapterError('REMOTE_TRANSPORT_FAILED') from None
            output.seek(0);raw=output.read(2*1024*1024+16385)
        if len(raw)>2*1024*1024+16384:raise triage.AdapterError('REMOTE_RESPONSE_LIMIT')
        parts=re.split(br'\r?\n\r?\n',raw,maxsplit=1)
        match=re.match(br'HTTP/[0-9.]+ ([0-9]{3})',parts[0])
        if len(parts)!=2 or not match:raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        status=int(match[1]);headers=email.parser.BytesParser().parsebytes(parts[0].split(b'\n',1)[1])
        if status>=400:raise triage.RemoteError(status,'REQUEST_REJECTED',triage.retry_delay(headers))
        if result.returncode:raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        if len(parts[1])>2*1024*1024:raise triage.AdapterError('REMOTE_RESPONSE_LIMIT')
        try:return json.loads(parts[1])
        except ValueError:raise triage.AdapterError('REMOTE_INVALID_JSON') from None


def client(token):
    executable=shutil.which('gh')
    return NativeGitHub(token,executable) if executable else triage.Http('https://api.github.com',{'Authorization':'Bearer '+token,'X-GitHub-Api-Version':'2026-03-10'})
