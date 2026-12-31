"""What is in a Minecraft server folder: which flavour, which game version, where the plugins go, and which jar holds the game data.

Allay reads the game's own data (recipes, loot tables, world generation) from the server's jar, so the graph always matches the server's
version. Paper keeps a merged jar in `versions/<v>/`; a vanilla `server.jar` is a bundler with the real jar inside it; both are handled.
"""
from __future__ import annotations

import json
import re
import shutil
import zipfile
from dataclasses import dataclass, field
from pathlib import Path


class InstallError(Exception):
    """A problem the person installing can fix; the message says how."""


# Flavours that load Bukkit plugins and that Allay's plugin can run on. Only Paper has been tried (README, "Platforms"); the others share
# the plugin API, so they should work, and the installer says so rather than claiming it.
PLUGIN_FLAVORS = ("paper", "purpur", "spigot", "bukkit")
TESTED_FLAVORS = ("paper",)
NEOFORGE_MC_VERSION = "1.21.1"             # the Minecraft version the NeoForge mod is built for (neoforge/gradle.properties)
RECIPE_DIR = "data/minecraft/recipe/"


@dataclass
class ServerInfo:
    path: Path
    flavor: str                                # paper, purpur, folia, spigot, bukkit, neoforge, or "unknown" (vanilla, Fabric, Forge...)
    mc_version: str | None
    notes: list[str] = field(default_factory=list)

    @property
    def plugins_dir(self) -> Path:
        return self.path / ("mods" if self.flavor == "neoforge" else "plugins")

    @property
    def can_run_plugins(self) -> bool:
        """Whether Allay can go here: as a plugin, or as a mod on NeoForge."""
        return self.flavor in PLUGIN_FLAVORS or self.flavor == "neoforge"


def parse_version(text: str) -> tuple[int, ...]:
    """'26.2' -> (26, 2); '1.21.4' -> (1, 21, 4). Anything after the numbers (snapshot names, build ids) is ignored."""
    m = re.match(r"\d+(?:\.\d+)*", text.strip())
    if not m:
        raise ValueError(f"not a Minecraft version: {text!r}")
    return tuple(int(p) for p in m.group(0).split("."))


def neoforge_mc_version(server: Path) -> str | None:
    """The Minecraft version of the NeoForge in a server or game folder: NeoForge 21.1.268 is for Minecraft 1.21.1. None without NeoForge.
    A launcher's folder can hold several: the one the mod is for if it is there, else the newest."""
    found = [parse_version(p.name) for p in server.glob("libraries/net/neoforged/neoforge/[0-9]*") if p.is_dir()]
    if not found:
        return None
    major, minor, *_ = max(found, key=lambda v: (f"1.{v[0]}.{v[1]}" == NEOFORGE_MC_VERSION, v))
    if major > 21:                           # from Minecraft 26.1 on, NeoForge carries the game's own numbers
        return f"{major}.{minor}"
    return f"1.{major}.{minor}" if minor else f"1.{major}"


def read_version(server: Path) -> str | None:
    """The game version the server runs: Paper's version_history.json, else the last start-up line in the log."""
    try:
        current = json.loads((server / "version_history.json").read_text(encoding="utf-8")).get("currentVersion", "")
        m = re.search(r"\(MC: ([^)]+)\)", current)
        if m:
            return m.group(1).strip()
    except (OSError, ValueError):
        pass
    try:
        found = re.findall(r"Starting minecraft server version (\S+)", (server / "logs" / "latest.log").read_text(encoding="utf-8", errors="replace"))
        if found:
            return found[-1]
    except OSError:
        pass
    return None


def detect(path: Path) -> ServerInfo:
    """Look at a server folder. Raises InstallError when it does not look like one."""
    path = Path(path)
    if not path.is_dir():
        raise InstallError(f"{path} is not a folder.")
    neoforge = neoforge_mc_version(path)
    if neoforge:                             # before the check below: a fresh NeoForge install has none of those files yet
        return ServerInfo(path=path, flavor="neoforge", mc_version=neoforge)
    if not ((path / "server.properties").exists() or (path / "plugins").is_dir() or any(path.glob("*.jar"))):
        raise InstallError(f"{path} does not look like a Minecraft server folder (no server.properties, plugins folder or jar). "
                           "Start the server once so it creates its files, then run this again.")
    names = " ".join(p.name.lower() for p in [*path.glob("*.jar"), *path.glob("versions/*/*.jar")])
    history = ""
    try:
        history = (path / "version_history.json").read_text(encoding="utf-8").lower()
    except OSError:
        pass
    if "folia" in names or "folia" in history:
        flavor = "folia"
    elif (path / "purpur.yml").exists() or "purpur" in names:
        flavor = "purpur"
    elif (path / "config" / "paper-global.yml").exists() or (path / "paper.yml").exists() or "paper" in history or "paper" in names:
        flavor = "paper"
    elif (path / "spigot.yml").exists():
        flavor = "spigot"
    elif (path / "bukkit.yml").exists():
        flavor = "bukkit"
    else:
        flavor = "unknown"
    info = ServerInfo(path=path, flavor=flavor, mc_version=read_version(path))
    if flavor == "folia":
        info.notes.append("Folia needs plugins built for its threading model; Allay's plugin is not.")
    elif flavor == "unknown":
        info.notes.append("This looks like a vanilla, Fabric or Forge server. Allay needs Paper (or Purpur or Spigot), or NeoForge for Minecraft 1.21.1. "
                          "Paper is a drop-in replacement for the vanilla server and keeps your world.")
    elif flavor not in TESTED_FLAVORS:
        info.notes.append(f"{flavor.title()} loads the same plugins as Paper but Allay has only been tried on Paper.")
    return info


# ----------------------------------------------------------------------------- the game data jar

def has_game_data(jar: Path) -> bool:
    try:
        with zipfile.ZipFile(jar) as z:
            return any(n.startswith(RECIPE_DIR) for n in z.namelist())
    except (OSError, zipfile.BadZipFile):
        return False


def find_game_data_jar(server: Path, extract_to: Path, version: str | None = None) -> Path | None:
    """The jar to build the graph from, or None. Looks at the merged jar Paper keeps in versions/, the patched or Mojang jar in cache/, and
    the jars in the folder itself, and the unpacked game NeoForge keeps in libraries/. A vanilla bundler has the real jar inside (META-INF/versions/<v>/server-<v>.jar): that is copied into
    `extract_to` and used from there. With `version`, only jars in a folder of that version count (a launcher keeps every version played)."""
    candidates = [*sorted(server.glob("versions/*/*.jar")), *sorted(server.glob("cache/*.jar")), *sorted(server.glob("*.jar")),
                  *sorted(server.glob("libraries/net/minecraft/server/*/*.jar"))]
    if version:
        candidates = [jar for jar in candidates if jar.parent.name.split("-")[0] == version]
    for jar in candidates:
        if has_game_data(jar):
            return jar
    for jar in candidates:
        try:
            with zipfile.ZipFile(jar) as z:
                nested = [n for n in z.namelist() if re.fullmatch(r"META-INF/versions/[^/]+/[^/]+\.jar", n)]
                for name in nested:
                    out = extract_to / f"{jar.stem}-{Path(name).name}"
                    if not out.exists():
                        extract_to.mkdir(parents=True, exist_ok=True)
                        with z.open(name) as src, out.open("wb") as dst:
                            shutil.copyfileobj(src, dst)
                    if has_game_data(out):
                        return out
        except (OSError, zipfile.BadZipFile):
            continue
    return None
