#!/usr/bin/env python3
"""Prove the one existing root-owned deployment alias; cache descendants stay symlink-free."""
import argparse
import json
import os
import pathlib
import stat

ALIAS = pathlib.Path('/var/lib/stream-agent-mac-mini-live')
PHYSICAL = pathlib.Path('/mnt/lima-colima/stream-agent-platform-20261119')


def require(value, reason):
    if not value:
        raise ValueError(reason)


def identity(path):
    value = path.stat()
    return {'dev': value.st_dev, 'inode': value.st_ino}


def resolve(cache, tools, alias=ALIAS, physical=PHYSICAL, owner=0, ancestor_floor=pathlib.Path('/')):
    cache, tools = pathlib.Path(cache), pathlib.Path(tools)
    require(cache.is_absolute() and tools.is_absolute()
            and str(cache) == os.path.normpath(cache) and str(tools) == os.path.normpath(tools), 'noncanonical mount spelling')
    require(cache.is_relative_to(tools) and tools.is_relative_to(alias)
            and tools != alias and cache != tools, 'unproved deployment mount namespace')
    link = alias.lstat()
    require(stat.S_ISLNK(link.st_mode) and link.st_uid == owner
            and os.readlink(alias) == str(physical), 'deployment alias changed')
    for path in [*alias.parents, physical, *physical.parents]:
        if not path.is_relative_to(ancestor_floor):
            continue
        value = path.lstat()
        require(stat.S_ISDIR(value.st_mode) and not value.st_mode & (stat.S_IWGRP | stat.S_IWOTH)
                and value.st_uid == owner, 'untrusted deployment root ancestor')
    canonical = {}
    for name, mounted in [('cache', cache), ('tools', tools)]:
        target = physical / mounted.relative_to(alias)
        for path in (target, *target.parents):
            require(not path.is_symlink(), 'symlink within physical namespace')
        require(target.is_dir() and identity(target) == identity(mounted), 'mount alias identity mismatch')
        canonical[name] = str(target)
        canonical[name + '_identity'] = identity(target)
        canonical[name + '_alias'] = str(mounted)
    require(alias.lstat() == link, 'deployment alias changed during proof')
    canonical['alias_root'] = str(alias)
    canonical['physical_root'] = str(physical)
    canonical['alias_metadata'] = {name: getattr(link, 'st_' + name) for name in
                                 ('dev', 'ino', 'uid', 'gid', 'mode', 'mtime_ns', 'ctime_ns')}
    return canonical


def validate(proof):
    require(proof == resolve(proof['cache_alias'], proof['tools_alias']), 'deployment namespace proof drift')
    return proof


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--cache', required=True)
    parser.add_argument('--tools', required=True)
    args = parser.parse_args()
    print(json.dumps(resolve(args.cache, args.tools), sort_keys=True))
