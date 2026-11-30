
#!/usr/bin/env python3
"""Experimental Nocturne Android build helper for FusionCore."""
from __future__ import annotations

import argparse
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile
from pathlib import Path

UPSTREAM = (
    "https://github.com/Veltrix-s/OnyxMenu/archive/"
    "7779298c15553baeabab95d8ab92b369d3a3af14.zip"
)

REQUIRED = {
    "Assembly-CSharp.dll",
    "BepInEx.Core.dll",
    "BepInEx.Unity.IL2CPP.dll",
    "0Harmony.dll",
    "Il2CppInterop.Runtime.dll",
    "UnityEngine.CoreModule.dll",
}


def run(command):
    subprocess.run(command, check=True)


def collect_dlls(*roots):
    found = {}
    for root in roots:
        for path in root.rglob("*.dll"):
            found.setdefault(path.name, path)

    missing = REQUIRED - set(found)
    if missing:
        raise SystemExit(
            "Missing required DLLs: " + ", ".join(sorted(missing))
        )
    return found


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True, type=Path)
    parser.add_argument("--interop", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    repo = args.repo.resolve()
    interop = args.interop.resolve()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)

    runtime_zip = (
        repo / "fusionApp/src/main/assets/BepInEx-arm64.zip"
    )
    if not runtime_zip.exists():
        raise SystemExit(f"FusionCore runtime archive not found: {runtime_zip}")

    with tempfile.TemporaryDirectory() as temporary:
        work = Path(temporary)

        runtime = work / "runtime"
        runtime.mkdir()

        with zipfile.ZipFile(runtime_zip) as archive:
            archive.extractall(runtime)

        dlls = collect_dlls(interop, runtime)

        upstream_zip = work / "upstream.zip"
        urllib.request.urlretrieve(UPSTREAM, upstream_zip)

        source_root = work / "source"
        source_root.mkdir()

        with zipfile.ZipFile(upstream_zip) as archive:
            archive.extractall(source_root)

        folders = list(source_root.iterdir())
        if not folders:
            raise SystemExit("Upstream source archive was empty.")

        source = folders[0]
        projects = [
            p for p in source.rglob("*.csproj")
            if "music" not in str(p).lower()
            and "winrt" not in str(p).lower()
        ]

        if not projects:
            raise SystemExit("No suitable Nocturne C# project was found.")

        project_dir = projects[0].parent

        # Remove Windows-only startup registrations and process restrictions.
        for cs in project_dir.rglob("*.cs"):
            relative = cs.relative_to(project_dir).as_posix().lower()

            if relative.startswith(("music/", "winrt/")):
                continue

            try:
                original = cs.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                continue

            lines = []
            for line in original.splitlines():
                if '[BepInProcess("Among Us.exe")]' in line:
                    continue
                if '[BepInProcess("Among Us")]' in line:
                    continue
                if "NocturneMusicPlayer" in line:
                    continue
                if "NocturneUpdateCheck" in line:
                    continue
                lines.append(line)

            cs.write_text("\n".join(lines) + "\n", encoding="utf-8")

        references = []
        for name, path in sorted(dlls.items()):
            assembly_name = name[:-4]
            references.append(
                f'<Reference Include="{assembly_name}">'
                f'<HintPath>{path}</HintPath>'
                f'<Private>false</Private></Reference>'
            )

        compile_items = []
        for cs in project_dir.rglob("*.cs"):
            relative = cs.relative_to(project_dir).as_posix().lower()
            if relative.startswith(("music/", "winrt/")):
                continue
            compile_items.append(
                f'<Compile Include="{cs}" />'
            )

        project_file = project_dir / "Nocturne.Android.csproj"
        project_file.write_text(
            '<Project Sdk="Microsoft.NET.Sdk">\n'
            '<PropertyGroup>\n'
            '<TargetFramework>net10.0</TargetFramework>\n'
            '<AssemblyName>NocturneMenu</AssemblyName>\n'
            '<EnableDefaultCompileItems>false</EnableDefaultCompileItems>\n'
            '<ImplicitUsings>enable</ImplicitUsings>\n'
            '<Nullable>disable</Nullable>\n'
            '</PropertyGroup>\n'
            '<ItemGroup>\n'
            + "\n".join(references)
            + "\n"
            + "\n".join(compile_items)
            + "\n</ItemGroup>\n</Project>\n",
            encoding="utf-8",
        )

        plugin_output = work / "plugin-output"
        run([
            "dotnet", "build", str(project_file),
            "-c", "Release", "-o", str(plugin_output)
        ])

        plugin = plugin_output / "NocturneMenu.dll"
        if not plugin.exists():
            raise SystemExit("NocturneMenu.dll was not produced.")

        packaged = output / "BepInEx-arm64-Nocturne.zip"
        with zipfile.ZipFile(runtime_zip) as original:
            with zipfile.ZipFile(
                packaged, "w", zipfile.ZIP_DEFLATED
            ) as updated:
                for item in original.infolist():
                    if item.is_dir():
                        continue
                    if item.filename.endswith("plugins/NocturneMenu.dll"):
                        continue
                    updated.writestr(item, original.read(item.filename))

                updated.writestr(
                    "BepInEx/plugins/NocturneMenu.dll",
                    plugin.read_bytes(),
                )

        shutil.copy2(plugin, output / "NocturneMenu.dll")

        print("Created Android Nocturne plugin package:")
        print(packaged)
        print("Android runtime behavior still requires testing.")


if __name__ == "__main__":
    main()
