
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
              raise SystemExit("Expected exactly one callActivityOnResume anchor; refusing unsafe edit")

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
              raise SystemExit("Expected exactly one callActivityOnDestroy anchor; refusing unsafe edit")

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
                      if (activity.isFinishing() || activity.isDestroyed()
                              || activity.getWindow() == null) return;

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
                              dp(activity, 124), dp(activity, 44),
                              Gravity.TOP | Gravity.END);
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
                              Log.w(TAG, "Could not detach native menu button", error);
                          }
                      });
                  } catch (Throwable error) {
                      Log.w(TAG, "Could not schedule native menu button removal", error);
                  }
              }

              private static void writeToggleMarker(Activity activity) {
                  try {
                      // This is the same directory BootstrapActivity exports as TMPDIR.
                      File sharedTemp = new File(activity.getCacheDir(), "fusion-tmp");
                      if (!sharedTemp.isDirectory() && !sharedTemp.mkdirs()) {
                          throw new IllegalStateException(
                                  "Cannot create shared temp directory: " + sharedTemp);
                      }

                      File marker = new File(sharedTemp, MARKER);
                      try (FileOutputStream output = new FileOutputStream(marker, false)) {
                          output.write("1".getBytes(StandardCharsets.UTF_8));
                          output.flush();
                      }

                      Log.i(TAG, "Native menu toggle marker written: " + marker);
                  } catch (Throwable error) {
                      Log.e(TAG, "Could not signal Nocturne menu toggle", error);
                  }
              }

              private static int dp(Context context, int value) {
                  return Math.round(value
                          * context.getResources().getDisplayMetrics().density);
              }
          }
          '''

          overlay.write_text(overlay_source, encoding="utf-8")

          final_source = runtime.read_text(encoding="utf-8")
          if "NocturneAndroidOverlay.attach(activity)" not in final_source:
              raise SystemExit("Native menu attach hook was not installed")
          if "NocturneAndroidOverlay.detach(activity)" not in final_source:
              raise SystemExit("Native menu detach hook was not installed")

          print("Installed native Android Nocturne menu button and lifecycle hooks.")
          PY
