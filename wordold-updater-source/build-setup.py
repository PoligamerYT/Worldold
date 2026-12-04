"""Build the shared Setup on Windows or macOS."""
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "build"
NAME = "Worldold Updater Setup"


def main():
    if sys.platform not in ("win32", "darwin"):
        raise SystemExit("Build Setup on Windows or macOS.")
    BUILD.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="worldold-java-") as tmp:
        classes = Path(tmp)
        subprocess.run(["javac", "--release", "8", "-d", str(classes),
                        str(ROOT / "src" / "WordoldUpdater.java")], check=True)
        with zipfile.ZipFile(BUILD / "wordold-updater.jar", "w", zipfile.ZIP_DEFLATED) as jar:
            jar.writestr("META-INF/MANIFEST.MF",
                         "Manifest-Version: 1.0\r\nPremain-Class: WordoldUpdater\r\n\r\n")
            jar.write(ROOT / "updater-version.txt", "wordold-updater-version.txt")
            for file in sorted(classes.glob("*.class")):
                jar.write(file, file.name)
    platform_options = ["--onefile"] if sys.platform == "win32" else [
        "--onedir", "--osx-bundle-identifier", "com.poligameryt.worldold.setup"]
    subprocess.run([sys.executable, "-m", "PyInstaller", "--noconfirm", "--windowed",
                    *platform_options, "--name", NAME,
                    "--add-data", f"{BUILD / 'wordold-updater.jar'}:.",
                    "--add-data", f"{ROOT / 'wordold-updater.json'}:.",
                    "--distpath", str(BUILD), "--workpath", str(BUILD / "pyinstaller" / "work"),
                    "--specpath", str(BUILD / "pyinstaller"), str(ROOT / "installer.pyw")], check=True)
    if sys.platform == "darwin":
        app = BUILD / f"{NAME}.app"
        subprocess.run(["codesign", "--verify", "--deep", "--strict", str(app)], check=True)
        archive = BUILD / f"Worldold-Updater-Setup-macOS-{platform.machine()}.zip"
        subprocess.run(["ditto", "-c", "-k", "--sequesterRsrc", "--keepParent", str(app), str(archive)], check=True)


if __name__ == "__main__":
    main()
