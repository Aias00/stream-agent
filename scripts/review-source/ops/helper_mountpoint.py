#!/usr/bin/env python3
"""Exact empty nested-bind mountpoint; never overwrite a helper or remove changed bytes."""
import argparse
import hashlib
import json
import os
import pathlib
import stat


def metadata(path):
    value = os.lstat(path)
    if not stat.S_ISREG(value.st_mode) or value.st_nlink != 1 or value.st_size != 0:
        raise ValueError('helper mountpoint is not the original empty regular file')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        opened = os.fstat(fd)
        if (opened.st_dev, opened.st_ino, opened.st_size) != (value.st_dev, value.st_ino, 0):
            raise ValueError('helper mountpoint changed during observation')
    finally:
        os.close(fd)
    return {name: getattr(value, 'st_' + name) for name in
            ('dev', 'ino', 'uid', 'gid', 'mode', 'size', 'mtime_ns', 'ctime_ns', 'nlink')}


def create(directory, uid, gid):
    directory = pathlib.Path(directory)
    if not directory.is_absolute() or directory.resolve(strict=True) != directory or directory.stat().st_mode & stat.S_IWOTH:
        raise ValueError('unproved helper parent directory')
    path = directory / 'git-supervisor'
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o444)
    try:
        os.fchown(fd, uid, gid)
        os.fsync(fd)
    finally:
        os.close(fd)
    parent = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(parent)
    finally:
        os.close(parent)
    return {'path': str(path), 'metadata': metadata(path), 'sha256': hashlib.sha256(b'').hexdigest()}


def remove(proof):
    path = pathlib.Path(proof['path'])
    if path.name != 'git-supervisor' or path.parent.resolve(strict=True) != path.parent:
        raise ValueError('unproved helper mountpoint path')
    if metadata(path) != proof['metadata'] or proof['sha256'] != hashlib.sha256(b'').hexdigest():
        raise ValueError('helper mountpoint changed; retain and diagnose')
    os.unlink(path)
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--directory', type=pathlib.Path)
    parser.add_argument('--remove-proof', type=pathlib.Path)
    args = parser.parse_args()
    if args.remove_proof:
        proof = json.loads(args.remove_proof.read_text())
        target = pathlib.Path(proof['path'])
        if not str(target).startswith('/mnt/lima-colima/stream-agent-platform-20261119/'):
            raise ValueError('foreign mountpoint namespace')
        remove(proof)
        print(json.dumps({'removed_exact_owned_empty_mountpoint': str(target)}))
    else:
        if args.directory is None or not str(args.directory).startswith('/mnt/lima-colima/stream-agent-platform-20261119/'):
            raise ValueError('foreign helper parent namespace')
        print(json.dumps(create(args.directory, 995, 995), sort_keys=True))
