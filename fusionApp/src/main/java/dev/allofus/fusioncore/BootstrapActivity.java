
name: Nocturne Android APK (Menu Fix)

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

      - name: Restore Android BootstrapActivity source
        shell: bash
        run: |
          set -euo pipefail
          curl --fail --location --silent --show-error https://raw.githubusercontent.com/modern29/FusionCore/9ab574aa8759c29b34a7a2ad1af5260237d52e0/fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java --output fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java
          grep -q 'configureRuntimeTempDirectory' fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java
          grep -q 'Os.setenv("TMPDIR"' fusionApp/src/main/java/dev/allofus/fusioncore/BootstrapActivity.java
          echo "Restored known-good BootstrapActivity.java."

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
        run: |
          git clone https://github.com/Veltrix-s/OnyxMenu.git nocturne-src
          git -C nocturne-src checkout 7779298c15553baeabab95d8ab92b369d3a3af14

      - name: Fix Nocturne Android menu button
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path

          java = Path("fusionApp/src/main/java/dev/allofus/fusioncore/hooks/GameRuntime.java")
          menu = Path("nocturne-src/src/Menu/NocturneMenu.cs")
          js = java.read_text(encoding="utf-8")
          cs = menu.read_text(encoding="utf-8-sig")

          imports = [
              "import android.graphics.Color;",
              "import android.graphics.drawable.GradientDrawable;",
              "import android.view.Gravity;",
              "import android.view.View;",
              "import android.widget.FrameLayout;",
              "import android.widget.TextView;",
              "import java.io.FileOutputStream;",
          ]
          marker = "import android.view.ViewGroup;"
          if marker not in js:
              raise SystemExit("GameRuntime ViewGroup import anchor missing")
          for item in imports:
              if item not in js:
                  js = js.replace(marker, marker + "\n" + item, 1)

          tracking = "        private final java.util.Set<Activity> gameActivities = Collections.newSetFromMap(new WeakHashMap<>());"
          if tracking not in js:
              raise SystemExit("GameRuntime gameActivities field anchor missing")
          if "nocturneButtons" not in js:
              js = js.replace(
                  tracking,
                  tracking + "\n        private final Map<Activity, View> nocturneButtons = Collections.synchronizedMap(new WeakHashMap<>());",
                  1
              )

          methods = r"""
                  private void attachNocturneButton(Activity activity) {
                      try {
                          if (nocturneButtons.containsKey(activity)) return;
                          android.view.Window window = activity.getWindow();
                          if (window == null) return;
                          View decor = window.getDecorView();
                          if (!(decor instanceof ViewGroup)) return;

                          float density = activity.getResources().getDisplayMetrics().density;
                          TextView button = new TextView(activity);
                          button.setText("☰  NOCTURNE");
                          button.setTextColor(Color.WHITE);
                          button.setTextSize(14f);
                          button.setGravity(Gravity.CENTER);
                          button.setPadding((int)(16 * density), (int)(10 * density),
                                            (int)(16 * density), (int)(10 * density));
                          button.setElevation(18f);
                          button.setClickable(true);
                          button.setFocusable(true);
                          GradientDrawable bg = new GradientDrawable(
                              GradientDrawable.Orientation.LEFT_RIGHT,
                              new int[] { Color.rgb(38, 40, 58), Color.rgb(92, 63, 150) });
                          bg.setCornerRadius(12 * density);
                          button.setBackground(bg);
                          button.setOnClickListener(v -> {
                              try {
                                  File dir = new File(activity.getCacheDir(), "fusion-tmp");
                                  if (!dir.exists() && !dir.mkdirs()) {
                                      Log.e("GameRuntime", "Cannot create Nocturne bridge directory");
                                      return;
                                  }
                                  File marker = new File(dir, "nocturne-menu-toggle");
                                  try (FileOutputStream out = new FileOutputStream(marker, false)) {
                                      out.write(1);
                                      out.flush();
                                  }
                              } catch (Exception e) {
                                  Log.e("GameRuntime", "Nocturne menu click bridge failed", e);
                              }
                          });

                          FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                              ViewGroup.LayoutParams.WRAP_CONTENT,
                              ViewGroup.LayoutParams.WRAP_CONTENT,
                              Gravity.TOP | Gravity.END);
                          lp.topMargin = (int)(72 * density);
                          lp.rightMargin = (int)(12 * density);
                          ((ViewGroup) decor).addView(button, lp);
                          nocturneButtons.put(activity, button);
                          Log.i("GameRuntime", "Nocturne Android menu button attached");
                      } catch (Exception e) {
                          Log.e("GameRuntime", "Could not attach Nocturne Android menu button", e);
                      }
                  }

                  private void detachNocturneButton(Activity activity) {
                      View button = nocturneButtons.remove(activity);
                      if (button != null && button.getParent() instanceof ViewGroup) {
                          ((ViewGroup) button.getParent()).removeView(button);
                      }
                  }
          """
          if "attachNocturneButton(Activity activity)" not in js:
              anchor = "        private void prepare(Activity activity) {"
              if anchor not in js:
                  raise SystemExit("GameRuntime prepare method anchor missing")
              js = js.replace(anchor, methods + "\n" + anchor, 1)

          old_resume = """        @Override public void callActivityOnResume(Activity activity) {
              if (gameActivities.contains(activity)) InstrumentationHooks.applyTargetOrientation(activity);
              original.callActivityOnResume(activity);
          }"""
          new_resume = """        @Override public void callActivityOnResume(Activity activity) {
              boolean isGame = gameActivities.contains(activity);
              if (isGame) InstrumentationHooks.applyTargetOrientation(activity);
              original.callActivityOnResume(activity);
              if (isGame) attachNocturneButton(activity);
          }"""
          if old_resume in js:
              js = js.replace(old_resume, new_resume, 1)
          elif new_resume not in js:
              raise SystemExit("GameRuntime callActivityOnResume anchor missing")

          old_destroy = """        @Override public void callActivityOnDestroy(Activity activity) {
              pendingIntents.remove(activity);
              gameActivities.remove(activity);
              original.callActivityOnDestroy(activity);
          }"""
          new_destroy = """        @Override public void callActivityOnDestroy(Activity activity) {
              detachNocturneButton(activity);
              pendingIntents.remove(activity);
              gameActivities.remove(activity);
              original.callActivityOnDestroy(activity);
          }"""
          if old_destroy in js:
              js = js.replace(old_destroy, new_destroy, 1)
          elif new_destroy not in js:
              raise SystemExit("GameRuntime callActivityOnDestroy anchor missing")

          poll = """
              private static float _nextAndroidTogglePoll;

              private static void PollAndroidToggle()
              {
          #if NOCTURNE_ANDROID
                  if (Time.unscaledTime < _nextAndroidTogglePoll) return;
                  _nextAndroidTogglePoll = Time.unscaledTime + 0.10f;
                  try
                  {
                      string temp = System.Environment.GetEnvironmentVariable("TMPDIR");
                      if (string.IsNullOrEmpty(temp)) return;
                      string marker = System.IO.Path.Combine(temp, "nocturne-menu-toggle");
                      if (System.IO.File.Exists(marker))
                      {
                          System.IO.File.Delete(marker);
                          ToggleRequest = true;
                      }
                  }
                  catch (System.Exception e)
                  {
                      UnityEngine.Debug.LogError("[Nocturne] Android menu button bridge: " + e);
                  }
          #endif
              }
          """
          if "PollAndroidToggle()" not in cs:
              update_anchor = "    public void Update()\n    {"
              if update_anchor not in cs:
                  raise SystemExit("NocturneMenu.Update anchor missing")
              cs = cs.replace(
                  update_anchor,
                  poll + "\n" + update_anchor + "\n        PollAndroidToggle();",
                  1
              )
          elif "PollAndroidToggle();" not in cs:
              cs = cs.replace(
                  "    public void Update()\n    {",
                  "    public void Update()\n    {\n        PollAndroidToggle();",
                  1
              )

          java.write_text(js, encoding="utf-8")
          menu.write_text(cs, encoding="utf-8")

          assert "Nocturne Android menu button attached" in js
          assert "attachNocturneButton(activity)" in js
          assert "detachNocturneButton(activity)" in js
          assert "PollAndroidToggle();" in cs
          assert "ToggleRequest = true;" in cs
          print("Installed native Android Nocturne button and verified its managed toggle bridge.")
          PY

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

          temp_anchor = "        ErrLog.Start();\n\n        InstallHarmonyXNoiseFilter();"
          temp_replacement = (
              "        ErrLog.Start();\n\n"
              "        try\n"
              "        {\n"
              "            var androidTemp = System.Environment.GetEnvironmentVariable(\"TMPDIR\");\n"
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
              "            Logger.LogError(\"Could not prepare Android temp directory: \" + tempError);\n"
              "        }\n\n"
              "        InstallHarmonyXNoiseFilter();"
          )

          if temp_anchor not in source:
              raise SystemExit("Expected plugin startup/temp anchor not found")
          source = source.replace(temp_anchor, temp_replacement, 1)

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
              "AddTracked<NocturneMenuButton>();"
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
          PY

      - name: Build FusionCore APK
        run: |
          chmod +x ./gradlew
          ./gradlew :fusionApp:assembleDebug --stacktrace

      - name: Verify Android menu button build integration
        shell: bash
        run: |
          set -euo pipefail
          grep -q 'Nocturne Android menu button attached' fusionApp/src/main/java/dev/allofus/fusioncore/hooks/GameRuntime.java
          grep -q 'PollAndroidToggle();' nocturne-src/src/Menu/NocturneMenu.cs
          grep -q 'ToggleRequest = true;' nocturne-src/src/Menu/NocturneMenu.cs
          echo "Native Android menu button and managed toggle bridge source checks passed."

      - name: Verify Nocturne is embedded in APK
        id: verify
        run: |
          set -euo pipefail
          APK="$(find fusionApp/build/outputs/apk/debug -maxdepth 1 -type f -name '*.apk' | head -n 1)"
          test -n "$APK"

          python3 - "$APK" <<'PY'
          import sys
          import zipfile
          from io import BytesIO

          with zipfile.ZipFile(sys.argv[1]) as apk:
              assets = [
                  n for n in apk.namelist()
                  if n.endswith("BepInEx-arm64.zip")
              ]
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
