#!/usr/bin/env python3
"""Check Git's index for unreviewed binary assets and common private-data formats."""
import subprocess
import sys
from pathlib import PurePosixPath

# Public-domain test fixtures, bundled models, Gradle wrapper, synthetic design mockup.
# Pin contents as well as paths so replacing an approved image cannot bypass the check.
APPROVED = {
    "android/app/src/androidTest/assets/met_marble_augustus.jpg": "3c3a426e483ba90e3cb860e3c22b8da75e6e28fc",
    "android/app/src/androidTest/assets/opencv_smoke_astronaut.png": "834cda0012478c5edc8d43bade96d315dedeaab4",
    "android/app/src/main/assets/face_models/face_detection_yunet_2023mar.onnx": "f9beb3044f3791affe1c2f0932af31927e2e4705",
    "android/app/src/main/assets/face_models/face_recognition_sface_2021dec.onnx": "6767be0994fb116658a8838a58c3fe3779185f32",
    "android/gradle/wrapper/gradle-wrapper.jar": "13372aef5e24af05341d49695ee84e5f9b594659",
    "design/search-ui/search-mockup-v3.png": "17c534e55a083737d5ff127bcf6e199541ea2f55",
}
DATA_SUFFIXES = frozenset(".jpg .jpeg .png .gif .webp .heic .heif .avif .bmp .tif .tiff .dng .raw .mp4 .mov .mkv .avi .wav .mp3 .m4a .db .sqlite .sqlite3 .bin .npy .npz .pkl .csv .jsonl .zip .tar .gz .7z".split())


def violation(path, oid, data):
    if APPROVED.get(path) == oid:
        return None
    if path in APPROVED:
        return "approved asset contents changed"
    if PurePosixPath(path).suffix.lower() in DATA_SUFFIXES:
        return "unapproved media/data file"
    if b"\0" in data:
        return "unapproved binary file"
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        return "unapproved non-UTF-8 file"
    return None


def check_index(cwd=None):
    entries = subprocess.check_output(["git", "ls-files", "--stage", "-z"], cwd=cwd).split(b"\0")
    pending = []
    failures = []
    for entry in filter(None, entries):
        metadata, path = entry.split(b"\t", 1)
        mode, oid, stage = metadata.decode("ascii").split()
        path = path.decode("utf-8")
        if stage != "0" or mode not in {"100644", "100755"}:
            failures.append((path, "unmerged or unsupported index entry"))
        elif APPROVED.get(path) != oid:
            pending.append((path, oid))
    # Inspect staged blobs, not possibly different working-tree contents.
    if pending:
        with subprocess.Popen(["git", "cat-file", "--batch"], cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
            for path, oid in pending:
                proc.stdin.write((oid + "\n").encode("ascii"))
                proc.stdin.flush()
                header = proc.stdout.readline().split()
                if len(header) != 3 or header[1] != b"blob":
                    raise RuntimeError("Unable to inspect staged blob: " + path)
                size = int(header[2])
                data = proc.stdout.read(size)
                if len(data) != size or proc.stdout.read(1) != b"\n":
                    raise RuntimeError("Incomplete staged blob: " + path)
                reason = violation(path, oid, data)
                if reason:
                    failures.append((path, reason))
            proc.stdin.close()
            if proc.wait() != 0:
                raise RuntimeError("git cat-file failed")
    return failures


if __name__ == "__main__":
    failures = check_index()
    for path, reason in failures:
        print(f"{path}: {reason}", file=sys.stderr)
    if not failures:
        print("Repository asset policy passed")
    sys.exit(bool(failures))
