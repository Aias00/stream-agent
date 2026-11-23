#!/usr/bin/env python3
"""Offline source-selection regression; never builds or invokes a vendor CLI."""
import importlib.util,json,pathlib,re,shutil,tempfile,unittest,sys,hashlib
ROOT=pathlib.Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('roles',ROOT/'scripts/build-deployed-roles.py')
roles=importlib.util.module_from_spec(spec);spec.loader.exec_module(roles)
sys.path.insert(0,str(ROOT/'scripts/review-source/ops'))
import verify_candidate
class RoleAssemblyTest(unittest.TestCase):
 def assemble(self,role,target):
  shutil.copytree(ROOT/'src/main/java',target)
  config=json.loads((ROOT/'build/deployed-roles.json').read_text())['roles'][role]
  for rel in config['excluded_sources']:(target/rel).unlink()
  for key in ['common_source_overrides','source_overrides']:
   if key in config:shutil.copytree(ROOT/config[key],target,dirs_exist_ok=True)
  return target
 def test_both_roles_select_current_engine_and_dependencies(self):
  for role in ['java','runtime']:
   with self.subTest(role=role),tempfile.TemporaryDirectory() as tmp:
    target=self.assemble(role,pathlib.Path(tmp)/'sources');roles.validate_canonical_sources(target)
    self.assertIn('withToolPolicy', (target/'org/streamagent/worker/engine/PiProcessEngine.java').read_text())
 def test_only_audited_gateway_transport_delta_remains(self):
  overrides=sorted(str(p.relative_to(ROOT)) for p in (ROOT/'src/roles').rglob('*.java'))
  adapter='src/roles/java/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java'
  self.assertEqual([adapter],overrides)
  canonical=(ROOT/'src/main/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java').read_text()
  gateway=(ROOT/adapter).read_text()
  # Ignore formatter import order/whitespace, but no other authored behavior may drift.
  def normalize(s):
   imports=sorted(re.findall(r'^import .*;',s,re.M))
   s=re.sub(r'^import .*;', '',s,flags=re.M)
   return imports,re.sub(r'\s+','',s)
  gateway=re.sub(r'    @Value\("\$\{agent.login.trusted-http-origins:}\"\)\s*private String trustedHttpOrigins = "";','',gateway)
  method=r'    private boolean localTransport\(ServerHttpRequest r\) \{.*?(?=    private void secure)'
  original=re.search(method,canonical,re.S).group()
  self.assertIn('trustedHttpOrigins.split',re.search(method,gateway,re.S).group())
  gateway=re.sub(method,lambda _:original,gateway,flags=re.S)
  self.assertEqual(normalize(canonical),normalize(gateway))
 def test_guard_rejects_stale_engine_and_missing_dependencies(self):
  for rel in ['worker/engine/PiProcessEngine.java','worker/engine/PiAcpProtocol.java','infrastructure/persistence/PiObservationQueries.java','infrastructure/transport/LoginOriginPolicy.java']:
   with self.subTest(source=rel),tempfile.TemporaryDirectory() as tmp:
    target=self.assemble('java',pathlib.Path(tmp)/'sources')
    source=target/'org/streamagent'/rel
    if 'PiProcessEngine' in rel:source.write_text('obsolete engine without tool policy')
    else:source.unlink()
    with self.assertRaisesRegex(AssertionError,'Required canonical assembly input changed'):
     roles.validate_canonical_sources(target)
 def test_verifier_handles_current_optional_overrides_without_omitting_sources(self):
  for role in ['java','runtime']:
   with self.subTest(role=role),tempfile.TemporaryDirectory() as tmp:
    target=self.assemble(role,pathlib.Path(tmp)/'sources')
    config=json.loads((ROOT/'build/deployed-roles.json').read_text())['roles'][role]
    expected=verify_candidate.assembled_source_hashes(ROOT,config)
    actual={str(p.relative_to(target)):roles.sha(p) for p in target.rglob('*') if p.is_file()}
    self.assertEqual(expected,actual)
    (target/'org/streamagent/worker/engine/PiProcessEngine.java').write_text('stale input')
    changed={str(p.relative_to(target)):roles.sha(p) for p in target.rglob('*') if p.is_file()}
    self.assertNotEqual(expected,changed)
 def test_verifier_preserves_historical_exclusions_and_override_precedence(self):
  with tempfile.TemporaryDirectory() as tmp:
   origin=pathlib.Path(tmp)
   for rel,body in {'src/main/java/One.java':'canonical','src/main/java/Drop.java':'excluded',
                    'common/One.java':'common','role/One.java':'role','role/Added.java':'added'}.items():
    p=origin/rel;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(body)
   config={'excluded_sources':['Drop.java'],'common_source_overrides':'common','source_overrides':'role'}
   expected=verify_candidate.assembled_source_hashes(origin,config)
   self.assertEqual({'One.java':hashlib.sha256(b'role').hexdigest(),
                    'Added.java':hashlib.sha256(b'added').hexdigest()},expected)
   config['excluded_sources']=['missing.java']
   with self.assertRaises(KeyError):verify_candidate.assembled_source_hashes(origin,config)
if __name__=='__main__':unittest.main()
