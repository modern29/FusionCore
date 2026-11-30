
name: Nocturne Android APK (Android Cache + Menu Fix)

on:
  workflow_dispatch:
    inputs:
      game_libs_version:
        description: "BepInEx version used by the Android runtime"
        required: true
        default: "6.0.0-be.788"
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
      BEPINEX_VERSION: ${{ inputs.game_libs_version || '6.0.0-be.788' }}

    steps:
      - name: Checkout FusionCore
        uses: actions/checkout@v4

      - name: Restore Android BootstrapActivity and configure private runtime directories
        shell: bash
        run: |
          set -euo pipefail
          FILE="fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java"

          curl --fail --location --silent --show-error \
            https://raw.githubusercontent.com/modern29/FusionCore/9ab574aa8759c29b34a7a2ad1af5260237d52e0/fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java \
            --output "$FILE"

          python3 - <<'PY'
          from pathlib import Path

          path = Path("fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java")
          source = path.read_text(encoding="utf-8")

          start_marker = "    private void configureRuntimeTempDirectory() {"
          end_marker = "\n    private void runBootstrapFlow"
          start = source.find(start_marker)
          end = source.find(end_marker, start)

          if start < 0 or end < 0:
              raise SystemExit("Could not locate configureRuntimeTempDirectory()")

          replacement = '''    private void configureRuntimeTempDirectory() {
                  File homeDir = new File(getFilesDir(), "fusion-home");
                  File cacheDir = new File(homeDir, ".cache");
                  File configDir = new File(homeDir, ".config");
                  File tempDir = new File(getCacheDir(), "fusion-tmp");

                  File[] directories = {homeDir, cacheDir, configDir, tempDir};
                  for (File directory : directories) {
                      if (!directory.isDirectory() && !directory.mkdirs()) {
                          throw new IllegalStateException(
                                  "Could not create private runtime directory: "
                                          + directory.getAbsolutePath()
                          );
                      }
                  }

                  try {
                      Os.setenv("HOME", homeDir.getAbsolutePath(), true);
                      Os.setenv("XDG_CACHE_HOME", cacheDir.getAbsolutePath(), true);
                      Os.setenv("XDG_CONFIG_HOME", configDir.getAbsolutePath(), true);
                      Os.setenv("TMPDIR", tempDir.getAbsolutePath(), true);
                      Os.setenv("TMP", tempDir.getAbsolutePath(), true);
                      Os.setenv("TEMP", tempDir.getAbsolutePath(), true);

                      Log.i(TAG, "Configured private HOME: " + homeDir.getAbsolutePath());
                      Log.i(TAG, "Configured private XDG cache: " + cacheDir.getAbsolutePath());
                      Log.i(TAG, "Configured private XDG config: " + configDir.getAbsolutePath());
                      Log.i(TAG, "Configured private temp: " + tempDir.getAbsolutePath());
                  } catch (Exception e) {
                      Log.e(TAG, "Failed to configure private Android runtime directories", e);
                      throw new IllegalStateException(
                              "Android runtime directory configuration failed", e
                      );
                  }
              }'''

          source = source[:start] + replacement + source[end:]

          required = (
              'Os.setenv("HOME"',
              'Os.setenv("XDG_CACHE_HOME"',
              'Os.setenv("XDG_CONFIG_HOME"',
              'Os.setenv("TMPDIR"',
              'Os.setenv("TMP"',
              'Os.setenv("TEMP"'
          )
          for item in required:
              if item not in source:
                  raise SystemExit(f"Missing environment setting: {item}")

          path.write_text(source, encoding="utf-8")
          print("Configured app-private HOME, XDG cache/config, and temp paths.")
          PY

          grep -q 'Os.setenv("HOME"' "$FILE"
          grep -q 'Os.setenv("XDG_CACHE_HOME"' "$FILE"
          grep -q 'Os.setenv("TMPDIR"' "$FILE"

      - name: Extract supplied Android interop assemblies
        shell: bash
        run: |
          set -euo pipefail
          ARCHIVE="interop/nocturne-full-interop(1).zip"
          test -s "$ARCHIVE" || { echo "Missing $ARCHIVE in repository"; exit 1; }
          mkdir -p /tmp/nocturne-android-interop
          unzip -oq "$ARCHIVE" -d /tmp/nocturne-android-interop
          test -s /tmp/nocturne-android-interop/Assembly-CSharp.dll
          test -s /tmp/nocturne-android-interop/Il2CppInterop.Runtime.dll

      - name: Checkout pinned Nocturne source
        shell: bash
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
        shell: bash
        run: |
          dotnet nuget remove source nuget.org || true
          dotnet nuget remove source bepinex || true
          dotnet nuget add source https://api.nuget.org/v3/index.json --name nuget.org
          dotnet nuget add source https://nuget.bepinex.dev/v3/index.json --name bepinex

      - name: Prepare Android-compatible Nocturne project
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path
          import os
          import re
          import xml.etree.ElementTree as ET

          root = Path("nocturne-src/src")
          project = root / "Nocturne.csproj"
          plugin = root / "Core/NocturnePlugin.cs"
          chat = root / "Chat/ChatPatches.cs"
          player_gfx = root / "Music/PlayerGfx.cs"

          for p in (project, plugin, chat, player_gfx):
              if not p.is_file():
                  raise SystemExit(f"Required upstream source missing: {p}")

          source = plugin.read_text(encoding="utf-8-sig")

          gate = '[BepInProcess("Among Us.exe")]'
          if gate not in source:
              raise SystemExit("Expected Windows BepInProcess gate was not found")
          source = source.replace(gate + "\n", "", 1)

          startup = (
              "        NocturneDependencies.Setup();\n"
              "        Logger = Log;\n"
              "        NocturneDependencies.FlushLog();"
          )
          if startup in source:
              source = source.replace(startup, "        Logger = Log;", 1)

          # Android cache/temp variables are set natively before the managed runtime starts.
          temp_anchor = "        ErrLog.Start();\n\n        InstallHarmonyXNoiseFilter();"
          temp_replacement = (
              "        ErrLog.Start();\n\n"
              "        try\n"
              "        {\n"
              "            var androidHome = System.Environment.GetEnvironmentVariable(\"HOME\");\n"
              "            var androidCache = System.Environment.GetEnvironmentVariable(\"XDG_CACHE_HOME\");\n"
              "            var androidTemp = System.Environment.GetEnvironmentVariable(\"TMPDIR\");\n"
              "            if (!string.IsNullOrWhiteSpace(androidHome))\n"
              "                System.Environment.SetEnvironmentVariable(\"HOME\", androidHome);\n"
              "            if (!string.IsNullOrWhiteSpace(androidCache))\n"
              "                System.Environment.SetEnvironmentVariable(\"XDG_CACHE_HOME\", androidCache);\n"
              "            if (!string.IsNullOrWhiteSpace(androidTemp))\n"
              "            {\n"
              "                System.IO.Directory.CreateDirectory(androidTemp);\n"
              "                System.Environment.SetEnvironmentVariable(\"TMPDIR\", androidTemp);\n"
              "                System.Environment.SetEnvironmentVariable(\"TMP\", androidTemp);\n"
              "                System.Environment.SetEnvironmentVariable(\"TEMP\", androidTemp);\n"
              "                Logger.LogInfo(\"Using app-private Android temp directory: \" + androidTemp);\n"
              "            }\n"
              "            else\n"
              "            {\n"
              "                Logger.LogWarning(\"TMPDIR was not provided by the Android bootstrap.\");\n"
              "            }\n"
              "        }\n"
              "        catch (System.Exception tempError)\n"
              "        {\n"
              "            Logger.LogError(\"Could not prepare Android runtime directories: \" + tempError);\n"
              "        }\n\n"
              "        InstallHarmonyXNoiseFilter();"
          )

          if temp_anchor not in source:
              raise SystemExit("Expected plugin startup/temp anchor not found")
          source = source.replace(temp_anchor, temp_replacement, 1)

          # Enable the Nocturne touch button. Upstream defaults this option to false.
          config_anchor = "        NocturneConfig.Bind(Config);"
          config_replacement = (
              config_anchor + "\n"
              "        NocturneConfig.MenuButton.Value = true;\n"
              "        Config.Save();\n"
              "        Logger.LogInfo(\"Android touch menu button enabled.\");"
          )
          if source.count(config_anchor) != 1:
              raise SystemExit("Expected exactly one NocturneConfig.Bind(Config) call")
          source = source.replace(config_anchor, config_replacement, 1)

          # Guard Harmony patching so startup can continue and log subsequent UI diagnostics.
          patch_pattern = (
              r"(?m)^(?P<indent>[ \t]*)"
              r"_harmony\.PatchAll\(typeof\(NocturnePlugin\)\.Assembly\);[ \t]*$"
          )

          def guard_patch(match):
              indent = match.group("indent")
              return (
                  f"{indent}_harmonyRef = _harmony;\n"
                  f"{indent}try\n"
                  f"{indent}{{\n"
                  f"{indent}    _harmony.PatchAll(typeof(NocturnePlugin).Assembly);\n"
                  f"{indent}    Logger.LogInfo(\"Nocturne Harmony patches applied.\");\n"
                  f"{indent}}}\n"
                  f"{indent}catch (System.Exception patchError)\n"
                  f"{indent}{{\n"
                  f"{indent}    Logger.LogError(\"Harmony patching failed on Android; continuing with Nocturne UI initialization: \" + patchError);\n"
                  f"{indent}}}"
              )

          source, patch_count = re.subn(patch_pattern, guard_patch, source)
          if patch_count != 1:
              raise SystemExit(f"Expected exactly one Harmony PatchAll call, found {patch_count}")

          # Do not assign the Harmony reference a second time after the guarded call.
          source = re.sub(
              r"(?m)^([ \t]*)_harmonyRef = _harmony;\n(?=[ \t]*ApplyTelemetryPreference\(\);)",
              "",
              source,
              count=1
          )

          add_pattern = re.compile(
              r"(?ms)^    private void AddTracked<T>\(\) where T : MonoBehaviour\n"
              r"    \{\n"
              r"        T comp = AddComponent<T>\(\);\n"
              r"        if \(comp != null\)\n"
              r"            _components\.Add\(comp\);\n"
              r"    \}"
          )
          new_add = "\n".join([
              "    private void AddTracked<T>() where T : MonoBehaviour",
              "    {",
              "        try",
              "        {",
              "            T comp = AddComponent<T>();",
              "            if (comp != null)",
              "            {",
              "                _components.Add(comp);",
              "                Logger?.LogInfo(\"Initialized Nocturne component: \" + typeof(T).FullName);",
              "            }",
              "            else",
              "            {",
              "                Logger?.LogError(\"Nocturne component returned null: \" + typeof(T).FullName);",
              "            }",
              "        }",
              "        catch (System.Exception componentError)",
              "        {",
              "            Logger?.LogError(\"Failed to initialize Nocturne component \" + typeof(T).FullName + \": \" + componentError);",
              "        }",
              "    }"
          ])
          source, add_count = add_pattern.subn(lambda _match: new_add, source)
          if add_count != 1:
              raise SystemExit(f"Expected exactly one AddTracked<T> method, found {add_count}")

          # Exclude desktop-only music and Discord components.
          for call in (
              "        AddTracked<NocturneMusicPlayer>();\n",
              "        AddTracked<NocturneDiscordPresence>();\n"
          ):
              if call not in source:
                  raise SystemExit(f"Expected optional registration missing: {call.strip()}")
              source = source.replace(call, "", 1)

          for call in (
              "AddTracked<NocturneMenu>();",
              "AddTracked<NocturneHud>();",
              "AddTracked<NocturneMenuButton>();",
              "AddTracked<NocturneGuiHost>();"
          ):
              if call not in source:
                  raise SystemExit(f"Required menu registration missing: {call}")

          plugin.write_text(source, encoding="utf-8")

          chat_source = chat.read_text(encoding="utf-8-sig")
          if chat_source.count("box.caretPos") != 2:
              raise SystemExit("Expected exactly two legacy caretPos references")
          chat.write_text(chat_source.replace("box.caretPos", "cur.Length"), encoding="utf-8")

          gfx_source = player_gfx.read_text(encoding="utf-8-sig")
          if "PlayerPoster.W" not in gfx_source:
              raise SystemExit("Expected PlayerPoster.W dependency was not found")
          player_gfx.write_text(gfx_source.replace("PlayerPoster.W", "300f"), encoding="utf-8")

          tree = ET.parse(project)
          xml = tree.getroot()
          pg = xml.find("PropertyGroup")
          if pg is None:
              pg = ET.SubElement(xml, "PropertyGroup")

          for tag, value in (
              ("TargetFramework", "net10.0"),
              ("DefineConstants", "$(DefineConstants);NOCTURNE_ANDROID"),
              ("CopyLocalLockFileAssemblies", "false")
          ):
              node = pg.find(tag)
              if node is None:
                  node = ET.SubElement(pg, tag)
              node.text = value

          for group in xml.findall("ItemGroup"):
              for item in list(group):
                  include = item.attrib.get("Include", "").replace("\\", "/").lower()
                  if item.tag == "ProjectReference" and "winrt/" in include:
                      group.remove(item)
                  elif item.tag == "EmbeddedResource" and (
                      include.endswith(".dll")
                      or any(x in include for x in ("winrt", "nocturnewinrt"))
                  ):
                      group.remove(item)

          android = ET.SubElement(xml, "ItemGroup")
          ET.SubElement(android, "Compile", {"Remove": "Extras/NocturneDiscordPresence.cs"})
          ET.SubElement(android, "Compile", {"Remove": "Music/**/*.cs"})
          ET.SubElement(android, "Compile", {"Include": "Music/PlayerGfx.cs"})
          ET.SubElement(android, "Compile", {"Remove": "Music/NocturneMusicPlayer.cs"})
          ET.SubElement(android, "Compile", {"Remove": "Music/PlayerPoster.cs"})
          ET.SubElement(android, "Compile", {"Remove": "Music/PlayerPanels.cs"})
          ET.SubElement(android, "Compile", {"Remove": "Music/PlayerCovers.cs"})
          ET.SubElement(
              android,
              "PackageReference",
              {
                  "Include": "BepInEx.Unity.IL2CPP",
                  "Version": os.environ["BEPINEX_VERSION"],
                  "PrivateAssets": "all",
                  "ExcludeAssets": "runtime;native"
              }
          )

          for target in list(xml.findall("Target")):
              if target.attrib.get("Name") == "CopyVersionedDll":
                  xml.remove(target)

          ET.indent(tree, space="  ")
          tree.write(project, encoding="utf-8", xml_declaration=True)
          print("Android Nocturne source prepared successfully.")
          PY

      - name: Restore and resolve Android interop references
        shell: bash
        run: |
          set -euo pipefail
          PROJECT="nocturne-src/src/Nocturne.csproj"
          dotnet restore "$PROJECT" --verbosity minimal

          python3 - <<'PY'
          from pathlib import Path
          import xml.etree.ElementTree as ET

          dll_root = Path("/tmp/nocturne-android-interop")
          project = Path("nocturne-src/src/Nocturne.csproj")
          dlls = {}

          for path in dll_root.rglob("*.dll"):
              dlls.setdefault(path.stem.lower(), path.resolve())

          if not dlls:
              raise SystemExit("No DLLs found in supplied Android interop archive")

          tree = ET.parse(project)
          root = tree.getroot()

          for group in root.findall("ItemGroup"):
              for ref in group.findall("Reference"):
                  name = ref.attrib.get("Include", "").split(",")[0].strip().lower()
                  if name in dlls:
                      hint = ref.find("HintPath")
                      if hint is None:
                          hint = ET.SubElement(ref, "HintPath")
                      hint.text = str(dlls[name])

          group = ET.SubElement(root, "ItemGroup")
          existing = {
              r.attrib.get("Include", "").split(",")[0].strip().lower()
              for g in root.findall("ItemGroup")
              for r in g.findall("Reference")
          }

          for name, path in sorted(dlls.items()):
              if name in existing:
                  continue
              ref = ET.SubElement(group, "Reference", {"Include": path.stem})
              ET.SubElement(ref, "HintPath").text = str(path)
              ET.SubElement(ref, "Private").text = "false"

          ET.indent(tree, space="  ")
          tree.write(project, encoding="utf-8", xml_declaration=True)
          print(f"Configured {len(dlls)} Android interop DLL references.")
          PY

          dotnet build "$PROJECT" --configuration Release --no-restore --verbosity minimal
          test -s "nocturne-src/src/bin/Release/net10.0/NocturneMenu.dll"

      - name: Embed Nocturne in FusionCore runtime
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path
          import os
          import zipfile

          runtime_zip = Path("fusionApp/src/main/assets/BepInEx-arm64.zip")
          plugin = Path("nocturne-src/src/bin/Release/net10.0/NocturneMenu.dll")

          if not runtime_zip.is_file() or not plugin.is_file():
              raise SystemExit("Runtime ZIP or compiled NocturneMenu.dll is missing")

          temp = runtime_zip.with_suffix(".zip.tmp")
          entry = "plugins/NocturneMenu.dll"

          with zipfile.ZipFile(runtime_zip) as src, zipfile.ZipFile(
              temp, "w", zipfile.ZIP_DEFLATED, compresslevel=9
          ) as dst:
              for info in src.infolist():
                  if info.filename != entry:
                      dst.writestr(info, src.read(info.filename))
              dst.write(plugin, entry)

          os.replace(temp, runtime_zip)

          with zipfile.ZipFile(runtime_zip) as check:
              if entry not in check.namelist():
                  raise SystemExit("Nocturne plugin failed runtime ZIP verification")
          print("Verified NocturneMenu.dll is embedded in the runtime ZIP.")
          PY

      - name: Build FusionCore APK
        shell: bash
        run: |
          chmod +x ./gradlew
          ./gradlew :fusionApp:assembleDebug --stacktrace

      - name: Verify Nocturne is embedded in APK
        id: verify
        shell: bash
        run: |
          set -euo pipefail
          APK="$(find fusionApp/build/outputs/apk/debug -maxdepth 1 -type f -name '*.apk' | head -n 1)"
          test -n "$APK"

          python3 - "$APK" <<'PY'
          import sys
          import zipfile
          from io import BytesIO

          with zipfile.ZipFile(sys.argv[1]) as apk:
              assets = [n for n in apk.namelist() if n.endswith("BepInEx-arm64.zip")]
              if len(assets) != 1:
                  raise SystemExit(f"Expected one BepInEx-arm64.zip, got {assets}")
              data = apk.read(assets[0])

          with zipfile.ZipFile(BytesIO(data)) as runtime:
              if "plugins/NocturneMenu.dll" not in runtime.namelist():
                  raise SystemExit("NocturneMenu.dll is missing from embedded runtime")

          print(f"Verified Nocturne is embedded in {sys.argv[1]}")
          PY

          echo "apk_path=$APK" >> "$GITHUB_OUTPUT"

      - name: Upload installable APK
        uses: actions/upload-artifact@v4
        with:
          name: Nocturne-Android-APK
          path: ${{ steps.verify.outputs.apk_path }}
          if-no-files-found: error
          retention-days: 14
