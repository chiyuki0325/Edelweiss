import base64
import json
import os
import platform
import stat
import sys
import time


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read(65536).strip()
    except OSError:
        return ""


def numbers(path):
    result = {}
    for line in read(path).splitlines():
        pair = line.split()
        if len(pair) >= 2 and pair[1].isdigit():
            result[pair[0].rstrip(":")] = int(pair[1])
    return result


def system():
    release = dict(line.split("=", 1) for line in read("/etc/os-release").splitlines() if "=" in line)
    mem = numbers("/proc/meminfo")
    total = mem.get("MemTotal", 0) * 1024
    available = mem.get("MemAvailable", mem.get("MemFree", 0)) * 1024
    cgroup = next((line[3:] for line in read("/proc/self/cgroup").splitlines() if line.startswith("0::")), "/")
    group = os.path.normpath("/" + cgroup.lstrip("/"))
    while True:
        path = "/sys/fs/cgroup" + group.rstrip("/")
        limit = read(path + "/memory.max")
        current = read(path + "/memory.current")
        if limit.isdigit() and current.isdigit() and 0 < int(limit) < total:
            total = int(limit)
            used = int(current) - numbers(path + "/memory.stat").get("inactive_file", 0)
            available = max(0, min(total, total - used))
        if group == "/":
            break
        group = os.path.dirname(group)
    container = read("/run/systemd/container") or os.environ.get("container")
    if os.path.exists("/.dockerenv"):
        container = "docker"
    elif os.path.exists("/run/.containerenv"):
        container = "podman"
    elif "lxc" in cgroup or os.path.exists("/dev/lxc"):
        container = "lxc"
    if os.environ.get("SSH_CONNECTION"):
        container = "ssh"
    uptime = read("/proc/uptime").split()
    cpu = next((line.split(":", 1)[1].strip() for line in read("/proc/cpuinfo").splitlines()
                if line.startswith("model name") and ":" in line), platform.machine())
    return dict(hostname=platform.node(), os=release.get("PRETTY_NAME", platform.system()).strip('"'),
                kernel=platform.release(), arch=platform.machine(), cpu=cpu, environment=container,
                cores=len(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else os.cpu_count(),
                uptime=int(float(uptime[0])) if uptime else None, memoryTotal=total, memoryAvailable=available,
                swapTotal=mem.get("SwapTotal", 0) * 1024, swapFree=mem.get("SwapFree", 0) * 1024)


def kind(mode):
    if stat.S_ISDIR(mode):
        return "directory"
    if stat.S_ISREG(mode):
        return "file"
    if stat.S_ISLNK(mode):
        return "link"
    return "special"


def entry(name, path, meta):
    return dict(name=name, path=path, kind=kind(meta.st_mode), size=meta.st_size,
                modified=int(meta.st_mtime * 1000), mode=stat.filemode(meta.st_mode))


def open_path(path, directory):
    parts = path.split("/")
    if not path.startswith("/") or ".." in parts or "\0" in path:
        raise ValueError("无效路径")
    parts = [p for p in parts if p and p != "."]
    if parts and parts[0] in ("proc", "sys", "dev"):
        raise ValueError("不能浏览内核和设备文件系统")
    fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
    try:
        for index, part in enumerate(parts):
            flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
            if directory or index < len(parts) - 1:
                flags |= os.O_DIRECTORY
            elif not stat.S_ISREG(os.stat(part, dir_fd=fd, follow_symlinks=False).st_mode):
                raise ValueError("仅支持读取普通文件")
            child = os.open(part, flags, dir_fd=fd)
            os.close(fd)
            fd = child
        return fd
    except BaseException:
        os.close(fd)
        raise


def listing(path, query):
    files = []
    pending = [path]
    query = query.casefold()
    scanned = skipped = 0
    deadline = time.monotonic() + 4
    truncated = False
    while pending and not truncated:
        folder = pending.pop()
        try:
            fd = open_path(folder, True)
        except (OSError, ValueError):
            if folder == path:
                raise
            skipped += 1
            continue
        try:
            with os.scandir(fd) as items:
                for item in items:
                    scanned += 1
                    if scanned > 60000 or len(files) >= 2000 or time.monotonic() > deadline:
                        truncated = True
                        break
                    name = item.name
                    full = os.path.join(folder, name)
                    try:
                        if query and item.is_dir(follow_symlinks=False):
                            pending.append(full)
                        if query in name.casefold():
                            files.append(entry(name, full, item.stat(follow_symlinks=False)))
                    except OSError:
                        skipped += 1
        finally:
            os.close(fd)
    files.sort(key=lambda item: (item["kind"] != "directory", item["name"].casefold()))
    return dict(entries=files, truncated=truncated, skipped=skipped)


def open_file(path):
    fd = open_path(path, False)
    try:
        meta = os.fstat(fd)
        if not stat.S_ISREG(meta.st_mode):
            raise ValueError("仅支持读取普通文件")
        return os.fdopen(fd, "rb"), meta
    except BaseException:
        os.close(fd)
        raise


def download(path):
    source, meta = open_file(path)
    with source:
        remaining = meta.st_size
        out = sys.stdout.buffer
        out.write(b"FILE" + remaining.to_bytes(8, "big"))
        out.flush()
        while remaining:
            block = source.read(min(remaining, 65536))
            if not block:
                raise EOFError("文件读取提前结束")
            out.write(block)
            remaining -= len(block)


def preview(path):
    source, meta = open_file(path)
    with source:
        data = source.read(1048576)
    result = entry(os.path.basename(path), path, meta)
    image = None
    for prefix, mime in [(b"\x89PNG\r\n\x1a\n", "image/png"), (b"\xff\xd8\xff", "image/jpeg"),
                         (b"GIF8", "image/gif"), (b"BM", "image/bmp"), (b"\x00\x00\x01\x00", "image/x-icon")]:
        if data.startswith(prefix):
            image = mime
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        image = "image/webp"
    if image:
        result.update(type="image", mime=image, data=base64.b64encode(data).decode() if len(data) == meta.st_size else "")
    elif b"\0" not in data[:8192]:
        data = data[:65536]
        result.update(type="text", data=data.decode("utf-8-sig", errors="replace"))
    else:
        data = data[:256]
        result.update(type="binary", data="\n".join(" ".join("%02X" % b for b in data[i:i+16]) for i in range(0,len(data),16)))
    result["truncated"] = len(data) < meta.st_size
    return result


args = json.loads(base64.b64decode(sys.argv[1]))
action = args["action"]
if action == "download":
    try:
        download(args["path"])
    except (OSError, ValueError, EOFError):
        sys.exit(1)
    sys.exit(0)

try:
    if action == "system":
        response = system()
    elif action == "files":
        response = listing(args["path"], args["query"])
    elif action == "preview":
        response = preview(args["path"])
    else:
        raise ValueError("未知操作")
except (OSError, ValueError) as error:
    response = dict(error=str(error))
print(json.dumps(response, ensure_ascii=False, separators=(",", ":")).encode("utf-8", "replace").decode())
