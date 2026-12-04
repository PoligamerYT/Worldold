"""Stage an immutable release and refresh the downloads in wordold-updater/latest."""
import hashlib
from pathlib import Path
import re
import shutil
import sys
from urllib.parse import quote
import zipfile

SETUP = "Worldold Updater Setup.exe"
AGENT = "wordold-updater.jar"
CONFIG = "wordold-updater.json"
MAC = ("Worldold-Updater-Setup-macOS-arm64.zip", "Worldold-Updater-Setup-macOS-x86_64.zip")
FILES = (SETUP, AGENT, CONFIG, *MAC)


def version_tuple(version):
    if not re.fullmatch(r"[0-9]{1,8}(\.[0-9]{1,8}){2}", version):
        raise ValueError(f"Invalid version: {version!r}")
    return tuple(map(int, version.split(".")))


def stage(source, destination):
    with zipfile.ZipFile(source / AGENT) as jar:
        version = jar.read("wordold-updater-version.txt").decode("ascii").strip()
    requested = version_tuple(version)
    manifest = destination / "latest.properties"
    release = destination / version
    latest = destination / "latest"
    if manifest.is_file():
        previous = dict(line.split("=", 1) for line in manifest.read_text().splitlines() if "=" in line)
        if version_tuple(previous["version"]) >= requested:
            print(f"No new version to publish. {previous['version']} is already current.")
            return
    for name in FILES:
        if (source / name).stat().st_size == 0:
            raise ValueError(f"Empty release artifact: {name}")
    if release.exists():
        raise ValueError(f"Release directory {release} already exists. Use a new version.")
    release.mkdir(parents=True)
    latest.mkdir(exist_ok=True)
    for name in FILES:
        shutil.copyfile(source / name, release / name)
        shutil.copyfile(release / name, latest / name)
    for name in (SETUP, *MAC):
        (destination / name).unlink(missing_ok=True)
    with (release / SETUP).open("rb") as executable:
        sha256 = hashlib.file_digest(executable, "sha256").hexdigest()
    manifest.write_bytes(f"version={version}\nsetup={version}/{quote(SETUP)}\nsha256={sha256}\n".encode("ascii"))
    print(f"Staged Worldold Updater {version}.")


if __name__ == "__main__":
    stage(Path(sys.argv[1]), Path(sys.argv[2]))
