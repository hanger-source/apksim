"""Pack the macOS runtime for local SDK use. Run after building the runtime and JRE."""
import hashlib
import io
from pathlib import Path
import subprocess
import tarfile

ROOT = Path(__file__).resolve().parents[1]
FILES = (
    "apksim", "LICENSE", "NOTICE", "THIRD-PARTY-NOTICES.md",
    "work/jdk.path", "work/apksim.jar", "work/jre", "work/runtime",
    "scripts/ctl.py", "scripts/mcp.py", "scripts/launch-options.tsv",
    "scripts/launch-config.sh", "scripts/use.sh", "scripts/finder.sh",
    "scripts/gles.sh", "scripts/avd.sh", "scripts/device-profile.py",
    "scripts/device-profile-args.py",
)


def normalize(entry):
    if "__pycache__" in entry.name.split("/") or entry.name.endswith((".pyc", ".DS_Store")):
        return None
    if not (entry.isfile() or entry.isdir()):
        raise ValueError(entry.name)
    entry.uid = entry.gid = entry.mtime = 0
    entry.uname = entry.gname = ""
    return entry


def package():
    subprocess.run(["git", "diff", "--quiet", "HEAD"], cwd=ROOT, check=True)
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    if (ROOT / "work/jdk.path").read_text().strip() != "work/jre":
        raise ValueError("Expected a self-contained work/jre")
    output = ROOT / "work/artifacts" / f"runtime-macos-arm64-{revision}.tar.gz"
    output.parent.mkdir(exist_ok=True)
    with tarfile.open(output, "x:gz", dereference=True, compresslevel=3) as archive:
        for name in FILES:
            archive.add(ROOT / name, arcname=name, filter=normalize)
        marker = tarfile.TarInfo("work/release")
        data = (revision + "\n").encode()
        marker.size = len(data)
        archive.addfile(marker, io.BytesIO(data))
    with output.open("rb") as stream:
        print(hashlib.file_digest(stream, "sha256").hexdigest(), output)


if __name__ == "__main__":
    package()
