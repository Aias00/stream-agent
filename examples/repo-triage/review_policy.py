"""PR-specific, lossless evidence planning; deliberately outside the platform core."""
from collections import Counter
import hashlib
from pathlib import PurePosixPath

import batched_review as batch


FOCUS = {
    'license': 'Review license/notice changes, attribution, dependency consistency and compliance risks. Do not treat license prose as executable source. Do not infer compliance from file names alone.',
    'dependency': 'Review dependency versions, compatibility, security and consistency with related manifests and notices.',
    'test': 'Review assertions, regression coverage and compatibility with the changed implementation.',
    'generated': 'Review generated changes for consistency and suspicious changes; identify missing generator evidence instead of assuming correctness.',
    'source': 'Review correctness, security, compatibility and cross-file contracts. Diff boundaries are not missing source code.',
    'documentation': 'Review documented behavior and compatibility with implementation; do not treat prose as executable source.',
}


def category(path):
    p=PurePosixPath(path.lower());name=p.name;parts=p.parts
    if 'licenses' in parts or name.startswith(('license','notice','copying','copyright')):
        return 'license'
    if name in ('pom.xml','package.json','package-lock.json','yarn.lock','pnpm-lock.yaml','go.mod','go.sum','cargo.lock','cargo.toml','requirements.txt','build.gradle','build.gradle.kts'):
        return 'dependency'
    if any(x in ('generated','generated-sources','vendor') for x in parts) or name.endswith(('.min.js','.min.css','.pb.go')):
        return 'generated'
    if any(x in ('test','tests','__tests__') for x in parts) or name.startswith('test_') or name.endswith(('test.java','test.py','.test.ts','.spec.ts')):
        return 'test'
    if p.suffix in ('.md','.rst','.adoc') or name.startswith('readme'):
        return 'documentation'
    return 'source'


def prepare(plan,version,policy=None,capability="repo.triage"):
    # Only new plans use this policy. Frozen v1-v3 plans retain their exact bytes,
    # node IDs and approval verification. Never infer capacity from a PR's size.
    import integration
    limit=(policy or integration.profile(version))['evidence_characters']
    result=plan | {'partition_strategy':'typed-lossless-v5','partition_budget':limit}
    docs=partitions(result)
    result['planning']={
        'policy':'typed-lossless-v5','files':len(plan['files']),
        'diff_characters':sum(len(f['patch']) for f in plan['files']),
        'file_categories':dict(Counter(category(f['path']) for f in plan['files'])),
        'partition_tasks':len(docs),'max_inflight_per_pr':batch.PARALLEL,
        'capacity_source':capability+'@'+version+' frozen execution configuration',
        'large_plan':len(docs)>100,
        'coverage':'All diff bytes retained; specialized review does not imply PASS.',
    }
    return result


def partitions(plan):
    limit=plan['partition_budget']
    common={k:plan[k] for k in ('repository','number','head_sha','base_sha','title')}
    # Keep PR background once per request, bounded at capture; no CI check list
    # in every fragment. Final synthesis still carries the authoritative CI gate.
    common['description']=plan.get('description','')
    docs=[];current=[];group=None

    def document(files,kind):
        return common | {'scope':'PARTITION','review_category':kind,'review_focus':FOCUS[kind],
                         'complete_diff':all(f['available'] for f in files),'files':files} | ({'evidence_render':'compact-audit-v1'} if plan.get('partition_strategy')=='typed-lossless-v5' else {})

    # Stable category/module grouping, preserving order within each group.
    groups={}
    for file in plan['files']:
        key=(category(file['path']),str(PurePosixPath(file['path']).parent))
        groups.setdefault(key,[]).append(file)
    for key,files in groups.items():
        kind=key[0]
        if current:docs.append(document(current,group));current=[]
        group=kind
        for file in files:
            whole=document([file],kind)
            if batch.size(whole)<=limit:
                segments=[file]
            else:
                overhead=batch.size(document([file | {'patch':''}],kind))
                # Reserve serialized space for neighboring evidence and anchors.
                target=limit-overhead-4000
                if target<1000:raise ValueError('Review metadata exceeds per-task budget')
                segments=batch.fragments(file,preserve_hunks=True,fragment_limit=target,
                                         line_limit=min(2200,target//2),hunk_limit=target)
            offset=0
            for fragment in segments:
                view={k:v for k,v in fragment.items() if k!='source_text'}
                if len(segments)>1:
                    length=len(fragment['source_text'])
                    view['source_span']={'start':offset,'end':offset+length,
                                         'sha256':hashlib.sha256(fragment['source_text'].encode()).hexdigest()}
                    view['neighbor_context']={'before':file['patch'][max(0,offset-200):offset],
                                              'after':file['patch'][offset+length:offset+length+200]}
                    offset+=length
                if current and batch.size(document(current+[view],kind))>limit:
                    docs.append(document(current,kind));current=[]
                if batch.size(document([view],kind))>limit:
                    raise ValueError('Review fragment exceeds per-task budget')
                current.append(view)
    if current:docs.append(document(current,group))
    return docs
