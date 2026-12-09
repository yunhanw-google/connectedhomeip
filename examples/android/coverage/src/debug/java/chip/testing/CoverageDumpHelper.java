/*
 *   Copyright (c) 2026 Project CHIP Authors
 *   All rights reserved.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package chip.testing;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Shared debug-only broadcast helper that dumps JaCoCo Java/Kotlin execution data and optionally
 * flushes native LLVM coverage profiles.
 */
public final class CoverageDumpHelper {
  private static final String TAG = "CoverageDumpHelper";
  public static final String EXTRA_COVERAGE_TOKEN = "coverage_token";
  private static final Pattern COVERAGE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
  private static final Object JACOCO_DUMP_LOCK = new Object();
  private static final Object NATIVE_FLUSH_LOCK = new Object();

  @FunctionalInterface
  private interface CoverageWriter {
    boolean writeTo(File tmpFile) throws Throwable;
  }

  private static final ExecutorService DUMP_EXECUTOR =
      Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "cirque-coverage-dump");
        thread.setDaemon(true);
        return thread;
      });

  private CoverageDumpHelper() {}

  public static void handleDumpBroadcastAsync(
      BroadcastReceiver receiver, Context context, Intent intent, Set<String> allowedActions) {
    handleDumpBroadcastAsync(receiver, context, intent, allowedActions, /* flushNative= */ true);
  }

  public static void handleDumpBroadcastAsync(
      BroadcastReceiver receiver,
      Context context,
      Intent intent,
      Set<String> allowedActions,
      boolean flushNative) {
    if (receiver == null) {
      handleDumpBroadcast(context, intent, allowedActions, flushNative);
      return;
    }
    final BroadcastReceiver.PendingResult pendingResult = receiver.goAsync();
    if (pendingResult == null) {
      handleDumpBroadcast(context, intent, allowedActions, flushNative);
      return;
    }
    final Context appContext =
        (context != null && context.getApplicationContext() != null)
            ? context.getApplicationContext()
            : context;
    try {
      DUMP_EXECUTOR.execute(() -> {
        try {
          handleDumpBroadcast(appContext, intent, allowedActions, flushNative);
        } finally {
          pendingResult.finish();
        }
      });
    } catch (RuntimeException e) {
      Log.e(TAG, "Failed to schedule async coverage dump", e);
      pendingResult.finish();
    }
  }

  public static void handleDumpBroadcast(
      Context context, Intent intent, Set<String> allowedActions) {
    handleDumpBroadcast(context, intent, allowedActions, /* flushNative= */ true);
  }

  public static void handleDumpBroadcast(
      Context context, Intent intent, Set<String> allowedActions, boolean flushNative) {
    if (context == null || intent == null || allowedActions == null) {
      Log.w(TAG, "Ignoring coverage dump broadcast with null context, intent, or allowedActions");
      return;
    }

    String action = intent.getAction();
    if (action == null || !allowedActions.contains(action)) {
      Log.w(TAG, "Ignoring unexpected broadcast action: " + action);
      return;
    }

    String token;
    try {
      token = intent.getStringExtra(EXTRA_COVERAGE_TOKEN);
    } catch (RuntimeException e) {
      Log.e(TAG, "Failed to read coverage_token extra; aborting coverage dump", e);
      return;
    }
    if (token != null && !COVERAGE_TOKEN_PATTERN.matcher(token).matches()) {
      Log.e(TAG, "Invalid coverage_token extra; aborting coverage dump");
      return;
    }

    File filesDir = context.getFilesDir();
    if (filesDir == null) {
      Log.e(TAG, "Context filesDir is null; aborting coverage dump");
      return;
    }

    dumpJacocoCoverage(filesDir, token);

    if (flushNative) {
      flushNativeCoverage(filesDir, token);
    }
  }

  private static boolean writeCoverageAtomically(
      File filesDir,
      String extension,
      String token,
      Object lock,
      String label,
      CoverageWriter writer) {
    String fileName =
        (token != null) ? ("coverage_" + token + "." + extension) : ("coverage." + extension);
    File tmpFile = new File(filesDir, fileName + ".tmp");
    File outFile = new File(filesDir, fileName);

    synchronized (lock) {
      if (tmpFile.exists() && !tmpFile.delete()) {
        Log.e(TAG, "Failed to remove stale temp " + label + " file: " + tmpFile.getAbsolutePath());
        return false;
      }
      if (outFile.exists() && !outFile.delete()) {
        Log.e(TAG, "Failed to remove stale " + label + " file: " + outFile.getAbsolutePath());
        return false;
      }

      boolean renamed = false;
      try {
        if (!writer.writeTo(tmpFile) || !tmpFile.exists() || tmpFile.length() == 0) {
          Log.w(TAG, label + " dump did not produce data at " + tmpFile.getAbsolutePath());
          return false;
        }
        if (!tmpFile.renameTo(outFile)) {
          Log.e(TAG, "Failed to rename " + label + " file to " + outFile.getAbsolutePath());
          return false;
        }
        renamed = true;
        Log.i(TAG, label + " written to " + outFile.getAbsolutePath());
        return true;
      } catch (Throwable t) {
        Log.e(TAG, "Failed to write " + label, t);
        return false;
      } finally {
        if (!renamed && tmpFile.exists()) {
          if (!tmpFile.delete()) {
            Log.w(TAG, "Failed to clean up temp " + label + " file: " + tmpFile.getAbsolutePath());
          }
        }
      }
    }
  }

  private static boolean dumpJacocoCoverage(File filesDir, String token) {
    return writeCoverageAtomically(
        filesDir,
        "ec",
        token,
        JACOCO_DUMP_LOCK,
        "JaCoCo coverage",
        tmpFile -> {
          Class<?> rtClass = Class.forName("org.jacoco.agent.rt.RT");
          Object agent = rtClass.getMethod("getAgent").invoke(null);
          if (agent == null) {
            Log.w(TAG, "JaCoCo RT.getAgent() returned null");
            return false;
          }
          Class<?> agentInterface = Class.forName("org.jacoco.agent.rt.IAgent");
          byte[] data =
              (byte[])
                  agentInterface.getMethod("getExecutionData", boolean.class).invoke(agent, false);
          if (data == null || data.length == 0) {
            Log.w(TAG, "JaCoCo agent returned empty execution data");
            return false;
          }
          try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
            fos.write(data);
          }
          return true;
        });
  }

  private static boolean flushNativeCoverage(File filesDir, String token) {
    return writeCoverageAtomically(
        filesDir,
        "profraw",
        token,
        NATIVE_FLUSH_LOCK,
        "Native coverage",
        tmpFile -> {
          Class<?> platformClass = Class.forName("chip.platform.AndroidChipPlatform");
          Method flushMethod = platformClass.getMethod("flushCoverageProfile", String.class);
          Object result = flushMethod.invoke(null, tmpFile.getAbsolutePath());
          return Boolean.TRUE.equals(result);
        });
  }
}
