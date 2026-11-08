#!/usr/bin/env python3
"""Register this reference application through administrator APIs, without exposing credentials."""
import argparse
import contextlib
import json
import os
import sys
from pathlib import Path
import time
import urllib.error
import urllib.parse
import urllib.request

import triage

PREFIX = "/api/admin/console"


def private_json(path, value):
    path = Path(path)
    temporary = path.with_name(path.name + ".next")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
    os.fchmod(fd, 0o600)
    with os.fdopen(fd, "w") as output:
        output.write(triage.encoded(value) + "\n")
        output.flush()
        os.fsync(output.fileno())
    temporary.replace(path)


class Admin:
    def __init__(self, origin, key, public_origin=None):
        self.http = triage.Http(origin, {})
        self.headers = {"Origin": public_origin or self.http.origin}
        if not key:
            raise ValueError("Set AGENT_ADMIN_KEY for initial registration")
        headers, response = self.raw("POST", PREFIX + "/login", {"key": key})
        self.headers.update(Cookie=headers["Set-Cookie"].split(";", 1)[0], **{"X-CSRF-Token": response["csrfToken"]})

    def raw(self, method, path, body=None):
        request = urllib.request.Request(self.http.origin + path, headers={**self.headers, "Content-Type": "application/json"}, data=None if body is None else triage.encoded(body).encode(), method=method)
        try:
            with self.http.opener.open(request, timeout=20) as response:
                data = response.read(2 * 1024 * 1024 + 1)
                if len(data) > 2 * 1024 * 1024:
                    raise ValueError("Administrator response budget exceeded")
                return response.headers, json.loads(data) if data else None
        except urllib.error.HTTPError as error:
            try:
                value = json.loads(error.read(8192)); code = value.get("code", "REQUEST_REJECTED")
                if not isinstance(code, str) or not triage.re.fullmatch(r"[A-Z_]{1,100}", code):
                    code = "REQUEST_REJECTED"
            except (ValueError, AttributeError):
                code = "REQUEST_REJECTED"
            finally:
                error.close()
            raise triage.RemoteError(error.code, code) from None

    def call(self, method, path, body=None):
        return self.raw(method, PREFIX + path, body)[1]

    def pages(self, path):
        values, cursor = [], None
        for _ in range(100):
            query = "&" if "?" in path else "?"
            page = self.call("GET", path + query + "limit=100" + ("&cursor=" + urllib.parse.quote(cursor, safe="") if cursor else ""))
            values.extend(page["items"])
            cursor = page.get("nextCursor")
            if not cursor:
                return values
        raise ValueError("Administrator catalog page budget exceeded")

    def close(self):
        with contextlib.suppress(Exception):
            self.call("POST", "/logout", {})


def matches(actual, desired):
    for key, value in desired.items():
        if key in ("revision", "updatedAt"):
            continue
        current = actual.get(key)
        if key in ("scopes", "grants", "allowedTools"):
            if sorted(current or []) != sorted(value):
                return False
        elif current != value:
            return False
    return all(actual.get(key) is None for key in ("processors", "modelBindingId", "executionProfileId", "retrievalProfile") if key not in desired)


def provision(admin, directory, state, save, tenant, subject, resource_access=False, publication_version="1",manifest_path=None):
    import integration
    manifest, _ = integration.document(manifest_path)
    contract = integration.profile(publication_version, manifest)
    source = manifest.parent
    files = contract.get('files', {})
    def load(name):
        value=files.get(name)
        if not isinstance(value,str) or not value:raise ValueError('Missing integration file: '+name)
        path=(source/value).resolve()
        if not path.is_relative_to(source) or path.stat().st_size>262144:raise ValueError('Invalid integration file')
        return json.loads(path.read_text())
    agent,capability,client,policy=[load(name) for name in ('agent','capability','client','tenant_policy')]
    if capability['version']!=publication_version or capability['agentId']!=agent['id']:raise ValueError('Integration capability binding mismatch')
    client['grants'] = [capability['id']+'@'+publication_version]
    if contract.get('review_mode')=='single':client['maxTaskSeconds']=capability['deadlineSeconds']
    if resource_access or contract['evidence']:
        client['scopes'] = sorted(set(client['scopes']) | {'context:read', 'context:write'})
    # Check the feature before registering anything. Missing client is valid only when the route exists.
    path = "/integrations/clients/" + client["id"]
    try:
        admin.call("GET", path + "/work-items?limit=1")
    except triage.RemoteError as error:
        if error.code != "CLIENT_NOT_FOUND":
            raise ValueError("WorkItem API unavailable; deploy V63 and enable AGENT_API_WORK_ITEMS_ENABLED before bootstrap") from None
    old = next((item for item in admin.call("GET", "/agents")["items"] if item["id"] == agent["id"]), None)
    if old is None:
        old = admin.call("POST", "/agents", agent)
    if not matches(old, agent):
        raise ValueError("Existing repo-triage Agent differs; bootstrap will not overwrite it")
    if files.get("execution_profile"):
        profile = load("execution_profile")
        current_profile = next((item for item in admin.pages("/integrations/execution-profiles") if item["id"] == profile["id"]), None)
        if current_profile is None:admin.call("PUT", "/integrations/execution-profiles/"+profile["id"], profile)
        elif not matches(current_profile, profile):raise ValueError("Existing execution profile differs; bootstrap will not overwrite it")
    published = next((item for item in admin.pages("/integrations/capabilities") if item["definition"]["capability"]["id"] == capability["id"] and item["definition"]["capability"]["version"] == capability["version"]), None)
    if published is None:
        if files.get('tool_policy'):
            admin.call("POST", "/integrations/agent-capabilities?expectedAgentRevision="+str(old['revision']),{'capability':capability,'agentTaskPolicy':load('tool_policy')})
        else:admin.call("POST", "/integrations/capabilities?expectedAgentRevision=" + str(old["revision"]), capability)
    elif not published.get("enabled") or not matches(published["definition"]["capability"], capability) or not matches(published["definition"]["agent"], agent):
        raise ValueError("Existing capability differs or is disabled; publish an explicitly reviewed version")
    old_client = next((item for item in admin.pages("/integrations/clients") if item["id"] == client["id"]), None)
    if old_client is None:
        admin.call("PUT", path, client)
    elif not matches(old_client, client):
        raise ValueError("Existing application differs; bootstrap will not overwrite grants or quotas")
    old_policy = admin.call("GET", path + "/business-tenant-policy")
    if old_policy["revision"] == 0:
        admin.call("PUT", path + "/business-tenant-policy", policy)
    elif not matches(old_policy, policy):
        raise ValueError("Existing tenant policy differs; bootstrap will not overwrite it")
    keys = admin.pages(path + "/keys")
    if state.get("phase") == "ISSUING":
        raise ValueError("Previous credential issuance outcome is unknown; inspect/revoke it in administration before recovering bootstrap state. No new key was issued")
    if state.get("credential"):
        credential = next((item for item in keys if item["id"] == state["credential"]["id"]), None)
        if not credential or credential["revoked"] or credential["expiresAt"] <= time.time() * 1000:
            raise ValueError("Saved credential expired or was revoked; explicitly rotate it rather than silently issuing another")
        if not set(client["scopes"]) <= set(credential.get("scopes", [])):
            raise ValueError("Saved credential lacks required scopes; explicitly grant and rotate it, bootstrap will not silently expand privileges")
    else:
        if keys:
            raise ValueError("Application already has credentials but none belongs to this bootstrap state; restore the original private state")
        state.update(phase="ISSUING"); save(state)
        issued = admin.call("POST", path + "/keys", {"scopes": client["scopes"], "expiresAt": int(time.time() * 1000) + 30 * 86400000})
        state.update(phase="READY", credential=issued["credential"], api_key=issued["apiKey"]); save(state)
    environment = {"AGENT_API_URL": state["origin"], "AGENT_API_KEY": state["api_key"], "AGENT_BUSINESS_TENANT": tenant, "AGENT_BUSINESS_SUBJECT": subject}
    environment["REPO_TRIAGE_INTEGRATION_CONFIG"]=str(manifest)
    state.update(application=client["id"],capability=capability["id"],version=publication_version);save(state)
    private_json(directory / "adapter-env.json", environment)
    return environment


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", default="data/repo-triage")
    parser.add_argument("--tenant", default="engineering")
    parser.add_argument("--subject", default="repo-triage-bot")
    parser.add_argument("--resource-access", action="store_true", help="Explicitly request context:read/write for source snapshots; existing drift still requires operator handling")
    parser.add_argument("--version", default="10", help="Exact capability version declared in the integration manifest")
    parser.add_argument("--integration-config", help="Integration manifest with publication files and business execution policy")
    parser.add_argument("--smoke", action="store_true", help="Run the two synthetic fixtures through the configured model")
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args()
    if args.timeout < 1 or any(not triage.re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}", value) for value in (args.tenant, args.subject)):
        raise ValueError("Invalid timeout or business identity")
    directory = Path(args.directory).expanduser().absolute();directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    with contextlib.closing(triage.Store(directory / "bootstrap-lock.sqlite")):
        origin = triage.Http(os.environ.get("AGENT_API_URL", ""), {}).origin
        binding = {"origin": origin, "tenant": args.tenant, "subject": args.subject}
        file = directory / "bootstrap-state.json"
        state = json.loads(file.read_text()) if file.exists() else {**binding, "phase": "NEW"}
        if any(state.get(k) != v for k, v in binding.items()):
            raise ValueError("Bootstrap state belongs to another origin or business identity")
        with contextlib.closing(Admin(origin, os.environ.get("AGENT_ADMIN_KEY"), os.environ.get("AGENT_ADMIN_ORIGIN"))) as admin:
            environment = provision(admin, directory, state, lambda value: private_json(file, value), args.tenant, args.subject, args.resource_access, args.version,args.integration_config)
        summary = {"application": state["application"], "capability": state["capability"]+"@"+args.version, "credential_id": state["credential"]["id"], "environment_file": str(directory / "adapter-env.json"), "status": "READY"}
        if args.smoke:
            with contextlib.closing(triage.Store(directory / "inbox.sqlite")) as inbox:
                inbox.bind({"origin": origin, "tenant": args.tenant, "subject": args.subject, "capability": state["capability"], "version": args.version})
                for item in json.loads(Path(__file__).with_name("sample-snapshots.json").read_text()):
                    inbox.enqueue(item)
                api = triage.Http(origin, {"X-API-Key": environment["AGENT_API_KEY"], "X-Agent-Tenant": args.tenant, "X-Agent-Subject": args.subject})
                end = time.monotonic() + args.timeout
                while True:
                    outcomes = triage.Processor(inbox, api, capability=state["capability"],version=args.version).process()
                    if any(item["state"] in ("OPERATOR_REQUIRED", "RETRY_REQUIRED", "FAILED") for item in outcomes):
                        raise ValueError("Smoke verification requires attention; private inbox preserved; no replacement tasks were created")
                    pending = inbox.db.execute("SELECT COUNT(*) FROM events WHERE state NOT IN ('DONE','WAITING','ANSWERED','SUPERSEDED')").fetchone()[0]
                    if not pending:
                        break
                    if time.monotonic() >= end:
                        raise ValueError("Smoke wait timed out; rerun with the same directory to resume")
                    time.sleep(min(3, max(0, end - time.monotonic())))
                summary["smoke"] = dict(inbox.db.execute("SELECT state,COUNT(*) FROM events GROUP BY state").fetchall())
        print(triage.encoded(summary))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, KeyError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
