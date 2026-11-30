name: Nocturne Android APK (Native Menu Fix)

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
        shell: bash
        run: |
          set -euo pipefail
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

          # Use the app-private temporary directory provided by BootstrapActivity.
          temp_anchor = "        ErrLog.Start();\n\n        InstallHarmonyXNoiseFilter();"
          temp_replacement = (
              "        ErrLog.Start();\n\n"
              "        // Use app-private temp storage on Android.\n"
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

          # Guard Harmony patching so a patch failure does not block menu initialization.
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

          # Replace AddTracked<T> by matching its C# structure, not whitespace-sensitive text.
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
              "AddTracked<NocturneMenuButton>();"
          ):
              if call not in source:
                  raise SystemExit(f"Required menu registration missing: {call}")

          plugin.write_text(source, encoding="utf-8")

          # Replace unsupported legacy TextBoxTMP caretPos references.
          chat_source = chat.read_text(encoding="utf-8-sig")
          if chat_source.count("box.caretPos") != 2:
              raise SystemExit("Expected exactly two legacy caretPos references")
          chat.write_text(chat_source.replace("box.caretPos", "cur.Length"), encoding="utf-8")

          # Keep shared graphics utility while removing desktop player dependencies.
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

      - name: Add managed Android menu-toggle bridge
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path

          root = Path("nocturne-src/src/Core")
          plugin = root / "NocturnePlugin.cs"
          bridge = root / "NocturneAndroidBridge.cs"
          source = plugin.read_text(encoding="utf-8-sig")
          anchor = "        AddTracked<NocturneMenuButton>();"
          if source.count(anchor) != 1:
              raise SystemExit("Expected exactly one NocturneMenuButton registration")
          source = source.replace(
              anchor,
              anchor + "\n        AddTracked<NocturneAndroidBridge>();",
              1
          )
          plugin.write_text(source, encoding="utf-8")

          bridge_source = r'''using System;
          using System.IO;
          using UnityEngine;

          namespace Nocturne;

          public sealed class NocturneAndroidBridge : MonoBehaviour
          {
              private float _nextPoll;

              public void Update()
              {
                  if (Time.unscaledTime < _nextPoll)
                      return;

                  _nextPoll = Time.unscaledTime + 0.10f;

                  try
                  {
                      string temp = Environment.GetEnvironmentVariable("TMPDIR");
                      if (string.IsNullOrEmpty(temp))
                          return;

                      string marker = Path.Combine(temp, "nocturne-menu-toggle");
                      if (!File.Exists(marker))
                          return;

                      File.Delete(marker);
                      NocturneMenu.ToggleRequest = true;
                      NocturnePlugin.Logger?.LogInfo("Native Android Nocturne menu toggle received.");
                  }
                  catch (Exception error)
                  {
                      NocturnePlugin.Logger?.LogWarning("Android menu-toggle bridge error: " + error);
                  }
              }
          }
          '''
          bridge.write_text(bridge_source, encoding="utf-8")
          print(f"Installed managed bridge: {bridge}")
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

      - name: Install native Android Nocturne menu button
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path

          runtime = Path("fusionApp/src/main/java/dev/allofus/fusioncore/hooks/GameRuntime.java")
          if not runtime.is_file():
              raise SystemExit(f"GameRuntime.java not found: {runtime}")

          source = runtime.read_text(encoding="utf-8")
          resume_anchor = "            original.callActivityOnResume(activity);\n"
          if source.count(resume_anchor) != 1:
              raise SystemExit(
                  "Expected exactly one callActivityOnResume anchor; refusing unsafe edit"
              )
          source = source.replace(
              resume_anchor,
              resume_anchor
              + "            if (gameActivities.contains(activity)) NocturneAndroidOverlay.attach(activity);\n",
              1
          )

          destroy_anchor = (
              "            pendingIntents.remove(activity);\n"
              "            gameActivities.remove(activity);\n"
          )
          if source.count(destroy_anchor) != 1:
              raise SystemExit(
                  "Expected exactly one callActivityOnDestroy anchor; refusing unsafe edit"
              )
          source = source.replace(
              destroy_anchor,
              "            if (gameActivities.contains(activity)) NocturneAndroidOverlay.detach(activity);\n"
              + destroy_anchor,
              1
          )
          runtime.write_text(source, encoding="utf-8")

          overlay = runtime.parent / "NocturneAndroidOverlay.java"
          overlay_source = r'''package dev.allofus.fusioncore.hooks;

          import android.app.Activity;
          import android.content.Context;
          import android.graphics.Color;
          import android.graphics.Typeface;
          import android.graphics.drawable.GradientDrawable;
          import android.util.Log;
          import android.util.TypedValue;
          import android.view.Gravity;
          import android.view.View;
          import android.view.ViewGroup;
          import android.widget.FrameLayout;
          import android.widget.TextView;

          import java.io.File;
          import java.io.FileOutputStream;
          import java.nio.charset.StandardCharsets;

          public final class NocturneAndroidOverlay {
              private static final String TAG = "NocturneAndroidOverlay";
              private static final int VIEW_ID = 0x4e4f4354;
              private static final String MARKER = "nocturne-menu-toggle";

              private NocturneAndroidOverlay() { }

              public static void attach(Activity activity) {
                  if (activity == null) return;
                  try {
                      activity.runOnUiThread(() -> attachOnUiThread(activity));
                  } catch (Throwable error) {
                      Log.e(TAG, "Could not schedule native menu button", error);
                  }
              }

              private static void attachOnUiThread(Activity activity) {
                  try {
                      if (activity.isFinishing() || activity.isDestroyed() || activity.getWindow() == null) return;
                      View decorView = activity.getWindow().getDecorView();
                      if (!(decorView instanceof FrameLayout)) {
                          Log.w(TAG, "Game decor view is not a FrameLayout; overlay skipped");
                          return;
                      }
                      FrameLayout decor = (FrameLayout) decorView;
                      if (decor.findViewById(VIEW_ID) != null) return;

                      TextView button = new TextView(activity);
                      button.setId(VIEW_ID);
                      button.setText("NOCTURNE");
                      button.setTextColor(Color.WHITE);
                      button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                      button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                      button.setGravity(Gravity.CENTER);
                      button.setAllCaps(false);
                      int horizontal = dp(activity, 14);
                      int vertical = dp(activity, 9);
                      button.setPadding(horizontal, vertical, horizontal, vertical);

                      GradientDrawable background = new GradientDrawable();
                      background.setColor(0xEE24183A);
                      background.setCornerRadius(dp(activity, 12));
                      background.setStroke(dp(activity, 1), 0xFFB78CFF);
                      button.setBackground(background);
                      button.setElevation(dp(activity, 7));
                      button.setContentDescription("Open Nocturne menu");
                      button.setOnClickListener(view -> writeToggleMarker(activity));

                      FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                              dp(activity, 124), dp(activity, 44), Gravity.TOP | Gravity.END);
                      params.topMargin = dp(activity, 18);
                      params.rightMargin = dp(activity, 14);
                      decor.addView(button, params);
                      Log.i(TAG, "Native Nocturne menu button attached");
                  } catch (Throwable error) {
                      Log.e(TAG, "Could not attach native Nocturne menu button", error);
                  }
              }

              public static void detach(Activity activity) {
                  if (activity == null) return;
                  try {
                      activity.runOnUiThread(() -> {
                          try {
                              if (activity.getWindow() == null) return;
                              View decor = activity.getWindow().getDecorView();
                              View button = decor.findViewById(VIEW_ID);
                              if (button != null && button.getParent() instanceof ViewGroup) {
                                  ((ViewGroup) button.getParent()).removeView(button);
                              }
                          } catch (Throwable error) {
                              Log.w(TAG, "Could not detach native Nocturne menu button", error);
                          }
                      });
                  } catch (Throwable error) {
                      Log.w(TAG, "Could not schedule native menu button removal", error);
                  }
              }

              private static void writeToggleMarker(Activity activity) {
                  try {
                      File runtimeRoot = new File(
                              activity.getDir("fusion_runtime", Context.MODE_PRIVATE),
                              activity.getPackageName());
                      if (!runtimeRoot.isDirectory() && !runtimeRoot.mkdirs()) {
                          throw new IllegalStateException("Cannot create app-private runtime directory: " + runtimeRoot);
                      }
                      File marker = new File(runtimeRoot, MARKER);
                      try (FileOutputStream output = new FileOutputStream(marker, false)) {
                          output.write("1".getBytes(StandardCharsets.UTF_8));
                          output.flush();
                      }
                      Log.i(TAG, "Native menu toggle marker written");
                  } catch (Throwable error) {
                      Log.e(TAG, "Could not signal Nocturne menu toggle", error);
                  }
              }

              private static int dp(Context context, int value) {
                  return Math.round(value * context.getResources().getDisplayMetrics().density);
              }
          }
          '''
          overlay.write_text(overlay_source, encoding="utf-8")

          # Fail early if either injected lifecycle hook is missing from the final source.
          final_source = runtime.read_text(encoding="utf-8")
          if "NocturneAndroidOverlay.attach(activity)" not in final_source:
              raise SystemExit("Native menu attach hook was not installed")
          if "NocturneAndroidOverlay.detach(activity)" not in final_source:
              raise SystemExit("Native menu detach hook was not installed")
          print("Installed native Android Nocturne menu button and lifecycle hooks.")
          PY

      - name: Use preinstalled Java toolchain in CI
        shell: bash
        run: |
          set -euo pipefail
          python3 - <<'PY'
          from pathlib import Path
          path = Path("settings.gradle.kts")
          source = path.read_text(encoding="utf-8")
          block = '''plugins {
              id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
          }
          '''
          if block not in source:
              raise SystemExit("Expected Foojay resolver plugin block not found; refusing to alter settings.gradle.kts")
          path.write_text(source.replace(block, "", 1), encoding="utf-8")
          print("Using the Java 17 toolchain already installed by setup-java; removed unnecessary Foojay resolver download.")
          PY

      - name: Build FusionCore APK
        shell: bash
        run: |
          set -euo pipefail
          chmod +x ./gradlew
          ./gradlew :fusionApp:assembleDebug --stacktrace

      - name: Verify Nocturne and native overlay are packaged
        id: verify
        shell: bash
        run: |
          set -euo pipefail
          APK="$(find fusionApp/build/outputs/apk/debug -maxdepth 1 -type f -name '*.apk' | head -n 1)"
          test -n "$APK"
          test -s "$APK"

          python3 - "$APK" <<'PY'
          import sys
          import zipfile
          from io import BytesIO

          apk_path = sys.argv[1]
          with zipfile.ZipFile(apk_path) as apk:
              assets = [name for name in apk.namelist() if name.endswith("BepInEx-arm64.zip")]
              if len(assets) != 1:
                  raise SystemExit(f"Expected one BepInEx-arm64.zip, got {assets}")
              runtime_data = apk.read(assets[0])
              dex_files = [name for name in apk.namelist() if name.endswith(".dex")]
              if not dex_files:
                  raise SystemExit("APK contains no classes.dex")
              dex_data = b"".join(apk.read(name) for name in dex_files)

          if b"NocturneAndroidOverlay" not in dex_data:
              raise SystemExit("Native Nocturne Android overlay is missing from compiled DEX")
          if b"NOCTURNE" not in dex_data:
              raise SystemExit("Native Nocturne menu button label is missing from compiled DEX")

          with zipfile.ZipFile(BytesIO(runtime_data)) as runtime:
              if "plugins/NocturneMenu.dll" not in runtime.namelist():
                  raise SystemExit("NocturneMenu.dll is missing from embedded runtime")
              plugin_data = runtime.read("plugins/NocturneMenu.dll")

          for required in (b"NocturneAndroidBridge", b"nocturne-menu-toggle", b"ToggleRequest"):
              if required not in plugin_data:
                  raise SystemExit(f"Managed menu bridge marker missing from embedded plugin: {required!r}")

          print(f"Verified native Android overlay and managed Nocturne menu bridge in {apk_path}")
          print("Verified NocturneMenu.dll is embedded in the APK runtime.")
          PY

          echo "apk_path=$APK" >> "$GITHUB_OUTPUT"

      - name: Upload installable APK
        uses: actions/upload-artifact@v4
        with:
          name: Nocturne-Android-APK
          path: ${{ steps.verify.outputs.apk_path }}
          if-no-files-found: error
          retention-days: 14
