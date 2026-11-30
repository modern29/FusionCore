name: Nocturne Android APK

on:
  workflow_dispatch:
    inputs:
      game_libs_version:
        description: "Among Us Android GameLibs version"
        required: true
        default: "2026.9.29"
        type: string

permissions:
  contents: read

concurrency:
  group: nocturne-android-${{ github.ref }}
  cancel-in-progress: true

jobs:
  build:
    runs-on: ubuntu-latest
    timeout-minutes: 45
    env:
      GAME_LIBS_VERSION: ${{ inputs.game_libs_version || '2026.9.29' }}
      BEPINEX_VERSION: "6.0.0-be.788"

    steps:
      - name: Checkout FusionCore
        uses: actions/checkout@v4

      - name: Checkout Nocturne source
        run: |
          git clone https://github.com/Veltrix-s/OnyxMenu.git nocturne-src
          git -C nocturne-src checkout 7779298c15553baeabab95d8ab92b369d3a3af14

      - name: Set up Java 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "17"

      - name: Set up .NET 10
        uses: actions/setup-dotnet@v4
        with:
          dotnet-version: "10.0.x"

      - name: Configure NuGet feeds
        run: |
          dotnet nuget add source https://api.nuget.org/v3/index.json --name nuget.org
          dotnet nuget add source https://nuget.bepinex.dev/v3/index.json --name bepinex

      - name: Prepare Android-compatible Nocturne project
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path
          import os
          import xml.etree.ElementTree as ET

          root = Path("nocturne-src/src")
          project = root / "Nocturne.csproj"
          plugin = root / "Core/NocturnePlugin.cs"
          deps = root / "Core/NocturneDependencies.cs"
          discord = root / "Extras/NocturneDiscordPresence.cs"

          for p in (project, plugin, deps, discord):
              if not p.is_file():
                  raise SystemExit(f"Required upstream source missing: {p}")

          # Remove the Windows executable-name gate for Android discovery.
          text = plugin.read_text(encoding="utf-8-sig")
          gate = '[BepInProcess("Among Us.exe")]'
          if gate not in text:
              raise SystemExit("Expected BepInProcess gate not found; upstream source changed.")
          text = text.replace(gate + "\n", "", 1)

          # Keep normal Nocturne initialization, but omit desktop-only embedded dependency extraction.
          startup = "        NocturneDependencies.Setup();\n        Logger = Log;\n        NocturneDependencies.FlushLog();"
          if startup not in text:
              raise SystemExit("Expected Nocturne initialization block not found.")
          text = text.replace(startup, "        Logger = Log;", 1)

          # Android MonoMod/Harmony can throw while applying one of the game patches.
          # Do not let that abort BasePlugin.Load before the Nocturne UI components are created.
          patch_block = "        InstallHarmonyXNoiseFilter();\n        _harmony.PatchAll(typeof(NocturnePlugin).Assembly);\n        _harmonyRef = _harmony;"
          guarded_patch_block = "        InstallHarmonyXNoiseFilter();\n        _harmonyRef = _harmony;\n        try\n        {\n            _harmony.PatchAll(typeof(NocturnePlugin).Assembly);\n        }\n        catch (System.Exception e)\n        {\n            Logger.LogError(\"Harmony patching failed on Android; continuing with menu initialization.\" + e);\n        }"
          if patch_block not in text:
              raise SystemExit("Expected Harmony initialization block not found in the workflow; refusing unsafe edit.")
          text = text.replace(patch_block, guarded_patch_block, 1)

          # Keep the update checker and all other non-desktop components.
          for call in (
              "        AddTracked<NocturneMusicPlayer>();\n",
              "        AddTracked<NocturneDiscordPresence>();\n",
          ):
              if call not in text:
                  raise SystemExit(f"Expected optional component registration not found: {call.strip()}")
              text = text.replace(call, "", 1)
          required_menu_calls = (
              "AddTracked<NocturneMenu>();",
              "AddTracked<NocturneHud>();",
              "AddTracked<NocturneMenuButton>();",
          )
          for call in required_menu_calls:
              if call not in text:
                  raise SystemExit(f"Required Nocturne menu initialization missing: {call}")
          plugin.write_text(text, encoding="utf-8")

          tree = ET.parse(project)
          xml = tree.getroot()

          def set_child(parent, tag, value):
              node = parent.find(tag)
              if node is None:
                  node = ET.SubElement(parent, tag)
              node.text = value

          pg = xml.find("PropertyGroup")
          if pg is None:
              pg = ET.SubElement(xml, "PropertyGroup")
          set_child(pg, "TargetFramework", "net10.0")
          set_child(pg, "DefineConstants", "$(DefineConstants);NOCTURNE_ANDROID")
          set_child(pg, "CopyLocalLockFileAssemblies", "false")

          for group in xml.findall("ItemGroup"):
              for item in list(group):
                  include = item.attrib.get("Include", "").replace("\\", "/").lower()
                  if item.tag == "ProjectReference" and "winrt/" in include:
                      group.remove(item)
                  elif item.tag == "EmbeddedResource" and any(x in include for x in (
                      "winrt.runtime.dll", "nocturnewinrt.dll",
                      "naudio.winmm.dll", "naudio.wasapi.dll"
                  )):
                      group.remove(item)

          android = ET.SubElement(xml, "ItemGroup")
          ET.SubElement(android, "Compile", {"Remove": "Extras/NocturneDiscordPresence.cs"})
          ET.SubElement(android, "Compile", {"Remove": "Music/**/*.cs"})
          ET.SubElement(android, "PackageReference", {
              "Include": "AmongUs.GameLibs.Android",
              "Version": os.environ["GAME_LIBS_VERSION"],
              "PrivateAssets": "all",
          })
          ET.SubElement(android, "PackageReference", {
              "Include": "BepInEx.Unity.IL2CPP",
              "Version": os.environ["BEPINEX_VERSION"],
              "PrivateAssets": "all",
              "ExcludeAssets": "runtime;native",
          })

          jpg = root / "NOCTURNE.jpg"
          png = root / "NOCTURNE.png"
          if not jpg.exists() and png.exists():
              for item in xml.iter("EmbeddedResource"):
                  if item.attrib.get("Include", "").replace("\\", "/") == "NOCTURNE.jpg":
                      item.set("Include", "NOCTURNE.png")

          for target in list(xml.findall("Target")):
              if target.attrib.get("Name") == "CopyVersionedDll":
                  xml.remove(target)

          ET.indent(tree, space="  ")
          tree.write(project, encoding="utf-8", xml_declaration=True)
          print("Prepared Android Nocturne build; music player excluded, update checker retained.")
          PY

      - name: Build Nocturne plugin
        run: |
          set -euo pipefail
          dotnet build nocturne-src/src/Nocturne.csproj \
            --configuration Release \
            --verbosity minimal
          test -s "nocturne-src/src/bin/Release/net10.0/NocturneMenu.dll"

      - name: Embed Nocturne in FusionCore runtime
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path
          import zipfile
          import os

          runtime_zip = Path("fusionApp/src/main/assets/BepInEx-arm64.zip")
          plugin = Path("nocturne-src/src/bin/Release/net10.0/NocturneMenu.dll")
          if not runtime_zip.is_file():
              raise SystemExit(f"FusionCore runtime archive not found: {runtime_zip}")
          if not plugin.is_file():
              raise SystemExit("NocturneMenu.dll was not built")

          temp = runtime_zip.with_suffix(".zip.tmp")
          entry = "plugins/NocturneMenu.dll"
          with zipfile.ZipFile(runtime_zip, "r") as src, zipfile.ZipFile(
              temp, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9
          ) as dst:
              for info in src.infolist():
                  if info.filename == entry:
                      continue
                  dst.writestr(info, src.read(info.filename))
              dst.write(plugin, entry)
          os.replace(temp, runtime_zip)

          with zipfile.ZipFile(runtime_zip) as check:
              if entry not in check.namelist():
                  raise SystemExit("Nocturne plugin did not embed into runtime ZIP")
          print(f"Embedded {entry} into {runtime_zip}")
          PY

      - name: Build FusionCore APK
        run: |
          set -euo pipefail
          chmod +x ./gradlew
          ./gradlew :fusionApp:assembleDebug --stacktrace

      - name: Verify Nocturne is inside the APK
        id: verify
        run: |
          set -euo pipefail
          APK="$(find fusionApp/build/outputs/apk/debug -maxdepth 1 -type f -name '*.apk' | head -n 1)"
          test -n "$APK"
          python3 - "$APK" <<'PY'
          import sys
          import zipfile
          from io import BytesIO

          apk_path = sys.argv[1]
          with zipfile.ZipFile(apk_path) as apk:
              assets = [n for n in apk.namelist() if n.endswith("BepInEx-arm64.zip")]
              if len(assets) != 1:
                  raise SystemExit(f"Expected one embedded BepInEx-arm64.zip, found {assets}")
              runtime_data = apk.read(assets[0])

          with zipfile.ZipFile(BytesIO(runtime_data)) as runtime:
              expected = "plugins/NocturneMenu.dll"
              if expected not in runtime.namelist():
                  raise SystemExit(f"APK runtime is missing {expected}")
          print(f"Verified Nocturne is embedded in {apk_path}")
          PY
          echo "apk_path=$APK" >> "$GITHUB_OUTPUT"

      - name: Upload single installable APK
        uses: actions/upload-artifact@v4
        with:
          name: Nocturne-Android-APK
          path: ${{ steps.verify.outputs.apk_path }}
          if-no-files-found: error
          retention-days: 14
