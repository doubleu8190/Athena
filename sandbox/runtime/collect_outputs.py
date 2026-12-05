#!/usr/bin/env python3
"""Collect regular files from /workspace/outputs as an uncompressed tar stream to stdout."""

import os
import stat
import sys
import tarfile


def env_int(name: str, default: int) -> int:
    raw = os.environ.get(name, "").strip()
    if not raw:
        return default
    try:
        val = int(raw)
        return val if val > 0 else default
    except ValueError:
        return default


def main() -> int:
    root = "/workspace/outputs"
    if not os.path.isdir(root):
        return 0

    max_files = env_int("ATHENA_SANDBOX_MAX_ARTIFACT_FILES", 10)
    max_file_bytes = env_int("ATHENA_SANDBOX_MAX_ARTIFACT_FILE_BYTES", 20 * 1024 * 1024)
    max_total_bytes = env_int("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", 50 * 1024 * 1024)

    rel_entries: list[str] = []
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        dirnames.sort()
        filenames.sort()
        # Check symlinked directories without traversing them
        kept_dirs: list[str] = []
        for d in dirnames:
            full_d = os.path.join(dirpath, d)
            if os.path.islink(full_d):
                rel_entries.append(os.path.relpath(full_d, root))
            else:
                kept_dirs.append(d)
        dirnames[:] = kept_dirs
        for fn in filenames:
            full_f = os.path.join(dirpath, fn)
            rel_entries.append(os.path.relpath(full_f, root))

    if not rel_entries:
        return 0

    rel_entries.sort()
    emitted_files = 0
    emitted_bytes = 0
    truncated = False
    warned_non_regular = False

    with tarfile.open(fileobj=sys.stdout.buffer, mode="w|") as tf:
        for rel in rel_entries:
            full = os.path.join(root, rel)
            try:
                st = os.lstat(full)
            except OSError:
                continue

            if not stat.S_ISREG(st.st_mode):
                if not warned_non_regular:
                    info = tarfile.TarInfo(name="outputs/.skipped_non_regular")
                    info.type = tarfile.SYMTYPE
                    info.linkname = ""
                    info.size = 0
                    info.mode = 0o777
                    tf.addfile(info)
                    warned_non_regular = True
                continue

            size = st.st_size
            if (
                emitted_files >= max_files
                or size > max_file_bytes
                or emitted_bytes + size > max_total_bytes
            ):
                truncated = True
                continue

            posix_rel = rel.replace(os.sep, "/")
            info = tarfile.TarInfo(name=f"outputs/{posix_rel}")
            info.size = size
            info.mode = 0o644
            info.uid = 1000
            info.gid = 1000
            info.uname = "sandbox"
            info.gname = "sandbox"
            info.mtime = int(st.st_mtime)
            try:
                with open(full, "rb") as fp:
                    tf.addfile(info, fp)
                emitted_files += 1
                emitted_bytes += size
            except OSError:
                continue

        if truncated:
            marker = tarfile.TarInfo(name=".athena_artifacts_truncated")
            marker.size = 0
            marker.mode = 0o644
            tf.addfile(marker)

    sys.stdout.buffer.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
