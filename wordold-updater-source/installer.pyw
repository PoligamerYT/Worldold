"""Install the Worldold Java agent into a Minecraft profile."""
import ctypes
from datetime import datetime
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import tkinter as tk
import zipfile
import uuid
from tkinter import filedialog, messagebox, ttk

JAR = "wordold-updater.jar"
SETUP = "Worldold Updater Setup.exe"
CONFIG = "wordold-updater.json"
ARGUMENT = re.compile(r'(?:[^"\s]+|"[^"]*")+')
PROFILE_FILES = ("launcher_profiles.json", "launcher_profiles_microsoft_store.json")
SK_INSTANCES = "instances.json"
CURSE_REGISTRY = "MinecraftGameInstance.json"


def atomic_write(path, contents):
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".worldold-", delete=False) as file:
        temporary = Path(file.name)
        try:
            file.write(contents)
            file.close()
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)


def agent_argument(game):
    jar = (game / JAR).as_posix()
    if "=" in jar:
        raise ValueError("La ruta del perfil no puede contener el carácter =.")
    return f'"-javaagent:{jar}={(game / CONFIG).as_posix()}"'


def curseforge_argument(game):
    if any(character.isspace() for character in str(game)):
        if sys.platform == "darwin":
            aliases = Path.home() / ".worldold-updater" / "profiles"
            if any(c.isspace() for c in str(aliases)):
                raise ValueError("CurseForge requiere una ruta del agente sin espacios.")
            aliases.mkdir(parents=True, exist_ok=True)
            alias = aliases / uuid.uuid5(uuid.NAMESPACE_URL, game.as_uri()).hex
            try:
                alias.symlink_to(game, target_is_directory=True)
            except FileExistsError:
                if not alias.is_symlink() or alias.resolve() != game:
                    raise ValueError("El enlace del perfil apunta a otra carpeta.")
            return agent_argument(alias)[1:-1]
        short_path = ctypes.windll.kernel32.GetShortPathNameW
        short_path.argtypes = (ctypes.c_wchar_p, ctypes.c_wchar_p, ctypes.c_uint)
        short_path.restype = ctypes.c_uint
        buffer = ctypes.create_unicode_buffer(32768)
        length = short_path(str(game), buffer, len(buffer))
        if not length or length >= len(buffer) or any(c.isspace() for c in buffer.value):
            raise ValueError("CurseForge requiere una ruta sin espacios para el agente JVM y Windows no tiene un nombre corto para esta carpeta.")
        game = Path(buffer.value)
    return agent_argument(game)[1:-1]


def is_worldold_argument(token):
    prefix = "-javaagent:"
    if not token.startswith(prefix):
        return False
    jar = token[len(prefix):].split("=", 1)[0]
    return Path(jar).name.casefold() == JAR


def add_argument(options, argument):
    for match in ARGUMENT.finditer(options):
        if is_worldold_argument(match[0].replace('"', "")):
            if match[0] == argument:
                return options
            options = options[:match.start()] + options[match.end():]
            return add_argument(options, argument)
    return f"{options.rstrip()} {argument}".lstrip()


def matching_sk_instances(document, path, game):
    instances = document.get("instances")
    if not isinstance(instances, list):
        return
    for instance in instances:
        if not isinstance(instance, dict) or not isinstance(instance.get("id"), str):
            continue
        directory = instance.get("directory")
        if isinstance(directory, str) and directory and (path.parent / directory).resolve() == game:
            yield instance


def add_sk_argument(options, argument):
    if options is None:
        options = []
    if not isinstance(options, list) or not all(isinstance(option, str) for option in options):
        raise ValueError("SKlauncher guarda los argumentos JVM en un formato distinto.")
    agent = argument[1:-1]  # SKlauncher stores each JVM argument as a separate array element.
    updated = []
    added = False
    for option in options:
        if is_worldold_argument(option.strip('"')):
            if not added:
                updated.append(agent)
                added = True
        else:
            updated.append(option)
    if not added:
        updated.append(agent)
    return updated


def game_directory(profile, config_parent):
    directory = profile.get("gameDir") or "."
    return (config_parent / directory).resolve()


def is_forge(version, root):
    if "neoforge" in version.casefold():
        return False
    if "forge" in version.casefold():
        return True
    # Custom installation names can hide the loader in the version ID.
    if not re.fullmatch(r"[\w.-]+", version) or version in (".", ".."):
        return False
    version_file = root / "versions" / version / f"{version}.json"
    try:
        document = json.loads(version_file.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return False
    return any(isinstance(library, dict)
               and str(library.get("name", "")).startswith("net.minecraftforge:forge:")
               for library in document.get("libraries", []))


def matching_profiles(path, game):
    document = json.loads(path.read_text(encoding="utf-8-sig"))
    profiles = document.get("profiles", {})
    if not isinstance(profiles, dict):
        return
    for key, profile in profiles.items():
        if not isinstance(profile, dict) or not isinstance(profile.get("gameDir", ""), (str, type(None))):
            continue
        if game_directory(profile, path.parent) != game:
            continue
        version = str(profile.get("lastVersionId", ""))
        if is_forge(version, path.parent):
            yield key, str(profile.get("name") or key), version


def curseforge_loader(document):
    loader = document.get("baseModLoader")
    if isinstance(loader, dict):
        name = loader.get("name")
        if isinstance(name, str) and name.casefold().startswith("forge-"):
            return name
    return None


def profile_files(game):
    roaming = Path(os.environ.get("APPDATA", game))
    if sys.platform == "darwin":
        support = Path.home() / "Library" / "Application Support"
        sk_instances = support / "sklauncher" / SK_INSTANCES
        minecraft = support / "minecraft"
    else:
        sk_instances = roaming / ".sklauncher" / SK_INSTANCES
        minecraft = roaming / ".minecraft"
    if sk_instances.is_file():
        yield sk_instances
    for parent in dict.fromkeys((game, *game.parents, minecraft)):
        for name in PROFILE_FILES:
            path = parent / name
            if path.is_file():
                yield path


def install_assets(game, assets):
    argument = agent_argument(game)
    atomic_write(game / JAR, (assets / JAR).read_bytes())
    if not (game / CONFIG).exists():
        atomic_write(game / CONFIG, (assets / CONFIG).read_bytes())
    return argument


def save_settings(changes):
    for path, before, after in changes:
        if path.read_bytes() != before:
            raise ValueError("El launcher modificó el perfil. Ciérralo y reintenta.")
        backup = path.with_name(f"{path.name}.worldold-{datetime.now():%Y%m%d-%H%M%S-%f}.bak")
        atomic_write(backup, before)
    written = []
    try:
        for path, before, after in changes:
            if path.read_bytes() != before:
                raise ValueError("El launcher modificó el perfil. Ciérralo y reintenta.")
            atomic_write(path, after)
            written.append((path, before, after))
    except (OSError, ValueError):
        for path, before, after in reversed(written):
            if path.read_bytes() == after:
                atomic_write(path, before)
        raise


def json_bytes(document):
    return (json.dumps(document, ensure_ascii=False, indent=2) + "\n").encode("utf-8")


def find_curseforge_registry(game, instance, extra_paths=()):
    roaming = Path(os.environ.get("APPDATA", Path.home() / "AppData" / "Roaming"))
    local = Path(os.environ.get("LOCALAPPDATA", Path.home() / "AppData" / "Local"))
    registry_name = "MinecraftGameInstance.json"
    legacy = local / "Overwolf" / "Curse" / "GameInstances"
    candidates = [roaming / "CurseForge" / "agent" / "GameInstances" / registry_name,
                  legacy / registry_name]
    if sys.platform == "darwin":
        support = Path.home() / "Library" / "Application Support"
        candidates = [support / folder / CURSE_REGISTRY for folder in (
            "CurseForge/agent/GameInstances", "CurseForge/GameInstances", "Overwolf/Curse/GameInstances")]
    for registry in dict.fromkeys((*extra_paths, *candidates)):
        try:
            contents = registry.read_bytes()
            document = json.loads(contents.decode("utf-8-sig"))
        except (OSError, ValueError):
            continue
        entries = document.get("instances") if isinstance(document, dict) else document
        if not isinstance(entries, list):
            continue
        matches = [entry for entry in entries if isinstance(entry, dict)
                   and isinstance(entry.get("installPath"), str) and entry["installPath"]
                   and Path(entry["installPath"]).resolve() == game
                   and (not instance.get("guid") or instance["guid"] == entry.get("guid"))]
        if len(matches) == 1 and isinstance(matches[0].get("javaArgsOverride"), (str, type(None))):
            return registry, contents, document, matches[0]
    raise ValueError("No se encontró el perfil en el registro de CurseForge. "
                     "Usa Buscar JSON para seleccionar MinecraftGameInstance.json.")


def install_curseforge(game, assets, path, before, instance, registry_paths=()):
    if path.parent != game or not curseforge_loader(instance):
        raise ValueError("La instancia Forge de CurseForge cambió. Vuelve a abrir el instalador.")
    field = "javaArgsOverride"
    registry, registry_before, entries, registered = find_curseforge_registry(game, instance, registry_paths)
    options = registered.get(field)
    if options is None:
        options = instance.get(field)
    if options is None:
        options = ""
    if not isinstance(options, str):
        raise ValueError("CurseForge guarda los argumentos de Java en un formato distinto.")

    argument = curseforge_argument(game)
    updated = add_argument(options, argument)
    changes = []
    for file, original, document, entry in (
            (path, before, instance, instance),
            (registry, registry_before, entries, registered)):
        if entry.get(field) != updated:
            entry[field] = updated
            changes.append((file, original, json_bytes(document)))
    install_assets(game, assets)
    save_settings(changes)
    return argument


def install_profile(game, assets, path, key, registry_paths=()):
    before = path.read_bytes()
    document = json.loads(before.decode("utf-8-sig"))
    sk_instance = path.name.casefold() == SK_INSTANCES
    if sk_instance:
        matches = [entry for entry in matching_sk_instances(document, path, game) if entry["id"] == key]
        if len(matches) != 1:
            raise ValueError("La instancia de SKlauncher cambió. Cierra SKlauncher y vuelve a abrir el instalador.")
        profile, field = matches[0], "jvmArgs"
    elif key is None:
        return install_curseforge(game, assets, path, before, document, registry_paths)
    else:
        profile, field = document.get("profiles", {}).get(key), "javaArgs"
        if not isinstance(profile, dict) or game_directory(profile, path.parent) != game:
            raise ValueError("El perfil cambió. Cierra el launcher y vuelve a abrir el instalador.")
    options = profile.get(field)
    argument = agent_argument(game)
    if sk_instance:
        updated = add_sk_argument(options, argument)
    else:
        if options is None:
            options = ""
        if not isinstance(options, str):
            raise ValueError("Este perfil guarda los argumentos de Java en un formato distinto.")
        updated = add_argument(options, argument)
    install_assets(game, assets)
    if updated != options:
        profile[field] = updated
        save_settings([(path, before, json_bytes(document))])
    return argument


class Installer:
    def __init__(self, root, game, assets):
        self.root = root
        self.game = game
        self.assets = assets
        self.profiles = []
        self.files = list(profile_files(game))
        self.game_label = tk.StringVar(value=str(game))
        root.title("Instalar Worldold Updater")
        root.minsize(700, 245)
        panel = ttk.Frame(root, padding=18)
        panel.pack(fill="both", expand=True)
        panel.columnconfigure(0, weight=1)
        ttk.Label(panel, text="Carpeta del perfil").grid(row=0, column=0, sticky="w")
        ttk.Label(panel, textvariable=self.game_label, wraplength=640).grid(row=1, column=0, sticky="w", pady=(0, 14))
        ttk.Label(panel, text="Perfil de juego · CurseForge, SKlauncher o Minecraft Launcher").grid(row=2, column=0, sticky="w")
        self.selector = ttk.Combobox(panel, state="readonly")
        self.selector.grid(row=3, column=0, columnspan=2, sticky="ew", pady=(3, 8))
        if sys.platform == "darwin":
            ttk.Button(panel, text="Cambiar carpeta del perfil…", command=self.choose_game).grid(
                row=0, column=1, sticky="e")
        choices = ttk.Frame(panel)
        choices.grid(row=4, column=0, sticky="w")
        ttk.Button(choices, text="Buscar carpeta del launcher…", command=self.browse_folder).pack(side="left")
        ttk.Button(choices, text="Buscar JSON…", command=self.browse).pack(side="left", padx=6)
        self.auto = ttk.Button(panel, text="Instalar en el perfil", command=self.automatic)
        self.auto.grid(row=4, column=1, sticky="e")
        self.status = ttk.Label(panel, wraplength=640)
        self.status.grid(row=5, column=0, columnspan=2, sticky="w", pady=(8, 0))
        self.refresh()

    def refresh(self):
        self.profiles.clear()
        labels = []
        instance = self.game / "minecraftinstance.json"
        try:
            document = json.loads(instance.read_text(encoding="utf-8-sig"))
            loader = curseforge_loader(document)
            if loader and "javaArgsOverride" in document:
                self.profiles.append((instance, None))
                labels.append(f"{document.get('name') or self.game.name} • {loader} • CurseForge")
        except (OSError, ValueError, AttributeError):
            pass
        for path in self.files:
            try:
                if path.name.casefold() == SK_INSTANCES:
                    document = json.loads(path.read_text(encoding="utf-8-sig"))
                    for instance in matching_sk_instances(document, path, self.game):
                        key = instance["id"]
                        self.profiles.append((path, key))
                        labels.append(f"{instance.get('name') or key} • {instance.get('versionId') or 'Minecraft'} • SKlauncher")
                    continue
                for key, name, version in matching_profiles(path, self.game):
                    self.profiles.append((path, key))
                    labels.append(f"{name} • {version} • {path.name}")
            except (OSError, ValueError, AttributeError, TypeError):
                continue
        self.selector["values"] = labels
        if labels:
            self.selector.current(0)
            self.auto.state(["!disabled"])
            self.status.configure(text="Cierra el launcher antes de instalar para que no sobrescriba el cambio.")
        else:
            self.selector.set("No se detectaron perfiles para esta carpeta")
            self.auto.state(["disabled"])
            self.status.configure(text="Si SKlauncher 3.2 usa --workDir, selecciona esa carpeta en Buscar carpeta del launcher.")

    def choose_game(self):
        folder = filedialog.askdirectory(parent=self.root)
        if folder:
            self.game = Path(folder).resolve()
            self.game_label.set(str(self.game))
            self.files = list(profile_files(self.game))
            self.refresh()

    def browse_folder(self):
        folder = filedialog.askdirectory(parent=self.root)
        if not folder:
            return
        found = [Path(folder).resolve() / name for name in (*PROFILE_FILES, SK_INSTANCES, CURSE_REGISTRY)]
        found = [path for path in found if path.is_file()]
        if not found:
            self.status.configure(text="No se encontraron archivos de perfiles en la carpeta elegida.")
            return
        self.files = list(dict.fromkeys(found + self.files))
        self.refresh()

    def browse(self):
        name = filedialog.askopenfilename(parent=self.root, filetypes=[("Perfiles JSON", "*.json")])
        if name:
            path = Path(name).resolve()
            if path not in self.files:
                self.files.insert(0, path)
            self.refresh()

    def automatic(self):
        selection = self.selector.current()
        if selection < 0:
            return
        try:
            registries = [path for path in self.files if path.name.casefold() == CURSE_REGISTRY.casefold()]
            install_profile(self.game, self.assets, *self.profiles[selection], registry_paths=registries)
        except (OSError, ValueError, AttributeError, TypeError) as error:
            messagebox.showerror("Error de instalación", str(error), parent=self.root)
            return
        self.status.configure(text="Instalado. Abre el launcher y pulsa Jugar en el perfil seleccionado.")


def wait_for_game(pid):
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.OpenProcess.argtypes = (ctypes.c_uint32, ctypes.c_int, ctypes.c_uint32)
    kernel.OpenProcess.restype = ctypes.c_void_p
    kernel.WaitForSingleObject.argtypes = (ctypes.c_void_p, ctypes.c_uint32)
    kernel.WaitForSingleObject.restype = ctypes.c_uint32
    kernel.CloseHandle.argtypes = (ctypes.c_void_p,)
    process = kernel.OpenProcess(0x00100000, False, pid)
    if not process:
        if ctypes.get_last_error() == 87:
            return
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        if kernel.WaitForSingleObject(process, 30_000) != 0:
            raise RuntimeError("Minecraft did not close in time. Restart the game to retry the update.")
    finally:
        kernel.CloseHandle(process)


def updater_version(path):
    with zipfile.ZipFile(path) as jar:
        version = jar.read("wordold-updater-version.txt").decode("ascii").strip()
    if not re.fullmatch(r"[0-9]{1,8}(\.[0-9]{1,8}){2}", version):
        raise ValueError("Invalid bundled updater version.")
    return tuple(map(int, version.split(".")))


def self_update(assets, target, pid, version):
    target = Path(target).resolve(strict=True)
    if target.name.casefold() != JAR or not re.fullmatch(r"[0-9]{1,8}(\.[0-9]{1,8}){2}", version):
        raise ValueError("Invalid self-update request.")
    bundled = assets / JAR
    expected = tuple(map(int, version.split(".")))
    if updater_version(bundled) != expected:
        raise ValueError("The installer does not contain the advertised updater version.")
    wait_for_game(int(pid))
    current_exe = Path(sys.executable).resolve()
    if updater_version(target) < expected:
        setup = target.parent / SETUP
        if getattr(sys, "frozen", False) and setup != current_exe:
            atomic_write(setup, current_exe.read_bytes())
        atomic_write(target, bundled.read_bytes())
    cache = target.parent / ".wordold-updater-cache"
    if cache.is_dir() and not cache.is_symlink():
        for item in cache.glob("Worldold Updater Setup-*.exe"):
            if item != current_exe and re.fullmatch(
                    r"Worldold Updater Setup-[0-9.]+-[0-9a-f]{64}\.exe", item.name):
                try:
                    item.unlink()
                except OSError:
                    pass


def finish_self_update(assets, args):
    try:
        self_update(assets, *args)
    except (OSError, RuntimeError, ValueError, KeyError, zipfile.BadZipFile) as error:
        title, message = "Worldold Updater", f"The updater could not finish updating.\n\n{error}"
        alert = messagebox.showerror
    else:
        title = "Worldold Updater"
        message = f"Updater {args[-1]} is ready. Open Minecraft again to continue."
        alert = messagebox.showinfo
    root = tk.Tk()
    root.withdraw()
    try:
        alert(title, message, parent=root)
    finally:
        root.destroy()


def startup_profile(executable):
    executable = Path(executable).resolve()
    if sys.platform == "darwin":
        for folder in executable.parents:
            if folder.suffix == ".app":
                return folder.parent
    return executable.parent


if __name__ == "__main__":
    if getattr(sys, "frozen", False):
        game = startup_profile(sys.executable)
        assets = Path(__file__).resolve().parent
    else:
        assets = Path(__file__).resolve().parent
        game = Path.cwd().resolve()
    if len(sys.argv) == 5 and sys.argv[1] == "--self-update":
        finish_self_update(assets, sys.argv[2:])
    else:
        root = tk.Tk()
        Installer(root, game, assets)
        root.mainloop()
