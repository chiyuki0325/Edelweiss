import base64
import hashlib
import json
import os
import re
import stat
import sys

args = json.loads(base64.b64decode(sys.argv[1]))
root = args["root"]
os.makedirs(root, mode=0o700, exist_ok=True)
flags = os.O_DIRECTORY | os.O_NOFOLLOW
parent = os.open(root, flags)
try:
    os.mkdir(args["agent"], mode=0o700, dir_fd=parent)
except FileExistsError:
    pass
directory = os.open(args["agent"], flags, dir_fd=parent)
os.close(parent)


def checksum(name):
    info = os.stat(name, dir_fd=directory, follow_symlinks=False)
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        return None
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    with os.fdopen(fd, "rb") as stream:
        digest = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
        return digest.hexdigest()


def remove(name):
    try:
        os.unlink(name, dir_fd=directory)
    except FileNotFoundError:
        pass


if args["action"] == "inspect":
    files = {}
    for name in os.listdir(directory):
        if re.fullmatch(r"[0-9]+\.jsonl", name):
            files[name] = checksum(name)
        elif re.fullmatch(r"\.export-[a-f0-9-]{36}\.tmp", name):
            remove(name)
    print(json.dumps(files))
elif args["action"] == "publish":
    temp = args["temp"]
    if checksum(temp) != args["checksum"]:
        raise ValueError("Session shard checksum mismatch: " + temp)
    if args["empty"]:
        remove(temp)
        remove(args["file"])
    else:
        os.replace(temp, args["file"], src_dir_fd=directory, dst_dir_fd=directory)
elif args["action"] == "remove":
    for name in args["files"]:
        remove(name)
else:
    raise ValueError("Invalid export operation")
