/*
 * Copyright (C) 2015 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.android.accessibility.talkback.monitor;

import static com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import androidx.annotation.VisibleForTesting;
import com.google.android.accessibility.talkback.Interpretation;
import com.google.android.accessibility.talkback.Pipeline;
import com.google.android.accessibility.talkback.Pipeline.InterpretationReceiver;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.broadcast.SameThreadBroadcastReceiver;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import org.checkerframework.checker.nullness.qual.NonNull;

/** Monitor battery charging status changes. Start charging Stop changing */
public class BatteryMonitor extends SameThreadBroadcastReceiver {
  private static final String TAG = "BatteryMonitor";

  // HAROLD: keys for the battery intent extras Android uses to report the charger's maximum
  // current (microamps) and voltage (microvolts). They are not public SDK constants, so they
  // are read by key, the same way SystemUI reads them.
  private static final String EXTRA_MAX_CHARGING_CURRENT = "max_charging_current";
  private static final String EXTRA_MAX_CHARGING_VOLTAGE = "max_charging_voltage";

  // HAROLD: below this maximum charging wattage a connection is announced as slow charging.
  // 7.5 W is the top of legacy USB charging (5 V / 1.5 A); anything under it is a slow charger
  // for a modern phone. Calibrate on device if James's chargers say otherwise.
  private static final double SLOW_CHARGING_MAX_WATTS = 7.5;

  // HAROLD (D-29): how long a power-connected announcement waits for its plug type
  // before speaking the generic charger phrase. The BATTERY_CHANGED broadcast that
  // follows a plug event normally completes it well inside this window.
  private static final long PLUG_TYPE_REREAD_DELAY_MS = 1500;

  private final Context context;

  private Pipeline.InterpretationReceiver pipeline;

  public static final int UNKNOWN_LEVEL = -1;
  private int batteryLevel = UNKNOWN_LEVEL;

  // HAROLD (D-30): the last known level, published process-wide at the same write sites
  // that maintain batteryLevel, so the compositor's status-bar substitution can read the
  // monitor's facts without a path to this instance (the compositor holds a Context and
  // node variables, not the service). UNKNOWN_LEVEL until the first successful read.
  private static volatile int lastKnownLevel = UNKNOWN_LEVEL;
  private boolean powerConnected;
  private boolean powerSaveMode;

  // HAROLD: the last non-zero BatteryManager plug type seen. Mandatory for disconnect
  // announcements: by the time ACTION_POWER_DISCONNECTED arrives, the live plugged value
  // already reads none, so the disconnect phrase must use the remembered type.
  private int lastPluggedType = 0;
  private int maxChargingCurrentMicroamps = -1;
  private int maxChargingVoltageMicrovolts = -1;
  // HAROLD: previous level, for threshold-crossing detection (James's battery triggers).
  private int previousBatteryLevel = UNKNOWN_LEVEL;

  // HAROLD (D-29): a power-connected announcement held briefly because its plug type
  // has not arrived yet. Exactly one announcement is emitted per plug event: either
  // the follow-up BATTERY_CHANGED broadcast completes it with the specific phrase, or
  // the delayed runnable speaks the generic phrase.
  private final Handler handler = new Handler(Looper.getMainLooper());
  private boolean powerAnnouncementPending;
  private final Runnable pendingPowerAnnouncementRunnable =
      () -> {
        if (!powerAnnouncementPending) {
          return;
        }
        powerAnnouncementPending = false;
        // Last chance: re-read the sticky intent before speaking, in case the plug
        // type has landed since the broadcast.
        Intent stickyBatteryIntent = getStickyBatteryIntent();
        if (stickyBatteryIntent != null) {
          updateFromBatteryIntent(stickyBatteryIntent);
        }
        emitPowerInterpretation();
      };

  public BatteryMonitor(Context context) {
    this.context = context;
    powerSaveMode = getPowerSaveModeState();
    BatteryManager batteryManager =
        (BatteryManager) this.context.getSystemService(Context.BATTERY_SERVICE);
    powerConnected = batteryManager.isCharging();
    // HAROLD: seed level / plug type / charging limits so the first announcements
    // (including the one right after "Harold starting") have real values. The sticky
    // battery intent is the primary seed, backstopped by BATTERY_PROPERTY_CAPACITY
    // (see refreshBatteryLevel).
    refreshBatteryLevel();
    // HAROLD (D-30): publish the seeded level (the write sites inside refreshBatteryLevel
    // already publish; this covers the seed as a site in its own right).
    lastKnownLevel = batteryLevel;
    previousBatteryLevel = batteryLevel;
  }

  public void setPipeline(@NonNull InterpretationReceiver pipeline) {
    if (pipeline == null) {
      throw new IllegalStateException();
    }
    this.pipeline = pipeline;
  }

  public IntentFilter getFilter() {
    final IntentFilter intentFilter = new IntentFilter();
    intentFilter.addAction(Intent.ACTION_BATTERY_CHANGED);
    intentFilter.addAction(Intent.ACTION_POWER_DISCONNECTED);
    intentFilter.addAction(Intent.ACTION_POWER_CONNECTED);
    intentFilter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
    return intentFilter;
  }

  @Override
  public void onReceiveIntent(Intent intent) {
    final String action = intent.getAction();
    if (action == null) {
      return;
    }

    switch (action) {
      case Intent.ACTION_BATTERY_CHANGED -> {
        updateFromBatteryIntent(intent);
        if (powerAnnouncementPending && lastPluggedType != 0) {
          // HAROLD (D-29): this broadcast's extras carry the plug type the held
          // power-connected announcement was waiting for — complete it now, in
          // Harold's specific phrasing, and cancel the delayed fallback.
          powerAnnouncementPending = false;
          handler.removeCallbacks(pendingPowerAnnouncementRunnable);
          emitPowerInterpretation();
        }
        announceBatteryLevelThresholdCrossings();
      }
      case Intent.ACTION_POWER_DISCONNECTED -> {
        powerConnected = false;
        // A disconnect supersedes any held connect announcement.
        powerAnnouncementPending = false;
        handler.removeCallbacks(pendingPowerAnnouncementRunnable);
        emitPowerInterpretation();
      }
      case Intent.ACTION_POWER_CONNECTED -> {
        powerConnected = true;
        // Refresh plug type and charging limits from the sticky intent: the POWER_CONNECTED
        // broadcast itself carries no battery extras.
        Intent stickyBatteryIntent = getStickyBatteryIntent();
        if (stickyBatteryIntent != null) {
          updateFromBatteryIntent(stickyBatteryIntent);
        }
        if (lastPluggedType != 0) {
          emitPowerInterpretation();
        } else {
          // HAROLD (D-29): the plug type has not arrived — on One UI the sticky intent
          // read at plug time can still show the pre-plug state, and speaking now would
          // strand the announcement in the generic phrase (and, before the rewording,
          // in the base's "Charging Started…" dialect). Hold the announcement
          // briefly: the BATTERY_CHANGED broadcast that follows a plug event carries
          // the plug type and completes it; the delayed runnable speaks the generic
          // phrase if it never arrives. Exactly one announcement either way.
          powerAnnouncementPending = true;
          handler.removeCallbacks(pendingPowerAnnouncementRunnable);
          handler.postDelayed(pendingPowerAnnouncementRunnable, PLUG_TYPE_REREAD_DELAY_MS);
        }
      }
      case PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> powerSaveMode = getPowerSaveModeState();
      default -> {
        // Do nothing.
      }
    }
  }

  /** HAROLD: reads level, plug type and charging limits out of a battery intent. */
  private void updateFromBatteryIntent(Intent intent) {
    int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
    int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
    batteryLevel = getBatteryLevel(scale, level);
    // HAROLD (D-30): publish the level at the same write site.
    lastKnownLevel = batteryLevel;
    int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
    if (plugged != 0) {
      lastPluggedType = plugged;
    }
    maxChargingCurrentMicroamps = intent.getIntExtra(EXTRA_MAX_CHARGING_CURRENT, -1);
    maxChargingVoltageMicrovolts = intent.getIntExtra(EXTRA_MAX_CHARGING_VOLTAGE, -1);
  }

  /**
   * HAROLD (D-29/D-31): (re)seeds the battery level from the sticky battery intent,
   * backstopping with {@code BatteryManager.BATTERY_PROPERTY_CAPACITY} when the sticky
   * read yields no level. The sticky read is the monitor's only seed and is not
   * reliable on every device (One UI); CAPACITY is synchronous and always available.
   */
  private void refreshBatteryLevel() {
    Intent stickyBatteryIntent = getStickyBatteryIntent();
    if (stickyBatteryIntent != null) {
      updateFromBatteryIntent(stickyBatteryIntent);
    }
    if (batteryLevel == UNKNOWN_LEVEL) {
      BatteryManager batteryManager =
          (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
      if (batteryManager != null) {
        int capacity = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (capacity >= 0 && capacity <= 100) {
          batteryLevel = capacity;
          // HAROLD (D-30): publish the level at the same write site.
          lastKnownLevel = batteryLevel;
        }
      }
    }
  }

  private Intent getStickyBatteryIntent() {
    try {
      return context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    } catch (Exception e) {
      // Stability rule: a failed battery read skips the announcement, never blocks the service.
      LogUtils.w(TAG, "Unable to read the sticky battery intent: %s", e);
      return null;
    }
  }

  private void emitPowerInterpretation() {
    if (pipeline == null) {
      return;
    }
    try {
      pipeline.input(
          EVENT_ID_UNTRACKED,
          new Interpretation.Power(
              /* connected= */ powerConnected,
              batteryLevel,
              /* powerSaveMode= */ powerSaveMode,
              lastPluggedType,
              /* slowCharging= */ powerConnected && isSlowCharging()));
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the power event: %s", e);
    }
  }

  /**
   * HAROLD: James's battery-level triggers — reaching 100%, and crossing 20% / 10% / 5%
   * downward. Only crossings speak; ordinary level ticks stay silent.
   */
  private void announceBatteryLevelThresholdCrossings() {
    if (pipeline == null || batteryLevel == UNKNOWN_LEVEL) {
      previousBatteryLevel = batteryLevel;
      return;
    }
    try {
      if (previousBatteryLevel != UNKNOWN_LEVEL) {
        if (previousBatteryLevel < 100 && batteryLevel == 100) {
          pipeline.input(
              EVENT_ID_UNTRACKED,
              new Interpretation.BatteryLevel(
                  batteryLevel, Interpretation.BatteryLevel.Reason.FULL));
        } else if (previousBatteryLevel > 20 && batteryLevel <= 20) {
          pipeline.input(
              EVENT_ID_UNTRACKED,
              new Interpretation.BatteryLevel(
                  batteryLevel, Interpretation.BatteryLevel.Reason.LOW_20));
        } else if (previousBatteryLevel > 10 && batteryLevel <= 10) {
          pipeline.input(
              EVENT_ID_UNTRACKED,
              new Interpretation.BatteryLevel(
                  batteryLevel, Interpretation.BatteryLevel.Reason.LOW_10));
        } else if (previousBatteryLevel > 5 && batteryLevel <= 5) {
          pipeline.input(
              EVENT_ID_UNTRACKED,
              new Interpretation.BatteryLevel(
                  batteryLevel, Interpretation.BatteryLevel.Reason.LOW_5));
        }
      }
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the battery level: %s", e);
    }
    previousBatteryLevel = batteryLevel;
  }

  /**
   * HAROLD: announces the current level once, as part of the composed service-start
   * line (D-31).
   *
   * @return true if the SERVICE_START interpretation was emitted — the caller then
   *     skips the plain spoken-feedback-on event, because Mappers composes the start
   *     line ("Harold starting, battery level 45%.") as one utterance from this
   *     interpretation; false if no level is available even after a re-read and the
   *     CAPACITY backstop, in which case the caller speaks the plain start line on
   *     its own.
   */
  public boolean announceLevelAtServiceStart() {
    if (pipeline == null) {
      return false;
    }
    if (batteryLevel == UNKNOWN_LEVEL) {
      // D-31: the level was seeded exactly once, in the constructor, from the sticky
      // intent; a start whose seed failed must not stay silent — re-read and backstop
      // before giving up.
      refreshBatteryLevel();
    }
    if (batteryLevel == UNKNOWN_LEVEL) {
      // A genuinely unreadable battery is the only silent case, and it logs.
      LogUtils.w(TAG, "No battery level available at service start; start line has no battery.");
      return false;
    }
    try {
      pipeline.input(
          EVENT_ID_UNTRACKED,
          new Interpretation.BatteryLevel(
              batteryLevel, Interpretation.BatteryLevel.Reason.SERVICE_START));
      return true;
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the battery level at service start: %s", e);
      return false;
    }
  }

  /** HAROLD: whether the current connection charges slowly, from Android's reported limits. */
  private boolean isSlowCharging() {
    if (maxChargingCurrentMicroamps <= 0 || maxChargingVoltageMicrovolts <= 0) {
      return false;
    }
    double maxWatts =
        (maxChargingCurrentMicroamps / 1_000_000.0) * (maxChargingVoltageMicrovolts / 1_000_000.0);
    return maxWatts < SLOW_CHARGING_MAX_WATTS;
  }

  @VisibleForTesting
  public static int getBatteryLevel(int scale, int level) {
    return (scale > 0 ? Math.round((level / (float) scale) * 100) : UNKNOWN_LEVEL);
  }

  /** HAROLD (D-30): the last battery level published by the monitor, or UNKNOWN_LEVEL. */
  public static int getLastKnownLevel() {
    return lastKnownLevel;
  }

  /**
   * HAROLD: the standalone battery sentence — "Battery level 20%." or "Battery power 20%."
   * — matching the phrasing the user picked in Harold's settings. When the user has not
   * picked one, the default follows the active gesture style (Decision 23): VoiceOver
   * Familiar defaults to "Battery power", every other style to "Battery level".
   *
   * <p>This is the single resolver every battery line goes through — the service-start
   * line and the charger lines via {@code Mappers} (which delegates here), and the
   * status-bar item via the compositor — so the phrasing can never drift between them.
   * (Extracted from {@code Mappers} in D-30, unchanged in behavior.)
   */
  public static String batterySentence(Context context, int percent) {
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(context);
    String phrasing;
    if (prefs.contains(context.getString(R.string.pref_harold_battery_phrasing_key))) {
      // An explicit choice in settings always wins.
      phrasing =
          SharedPreferencesUtils.getStringPref(
              prefs,
              context.getResources(),
              R.string.pref_harold_battery_phrasing_key,
              R.string.pref_harold_battery_phrasing_default);
    } else {
      String preset =
          SharedPreferencesUtils.getStringPref(
              prefs,
              context.getResources(),
              R.string.pref_harold_gesture_preset_key,
              R.string.pref_harold_gesture_preset_default);
      phrasing =
          context.getString(R.string.pref_harold_gesture_preset_value_voiceover).equals(preset)
              ? "power"
              : "level";
    }
    int templateRes =
        "power".equals(phrasing)
            ? R.string.template_harold_battery_power
            : R.string.template_harold_battery_level;
    return context.getString(templateRes, String.valueOf(percent));
  }

  public String getBatteryStateDescription() {
    return context.getString(
        R.string.template_battery_state,
        powerConnected ? context.getString(R.string.notification_type_status_connected) : "",
        batteryLevel != UNKNOWN_LEVEL
            ? String.valueOf(batteryLevel)
            : context.getString(R.string.notification_battery_level_unknown),
        powerSaveMode ? context.getString(R.string.notification_battery_saver_mode) : "");
  }

  private boolean getPowerSaveModeState() {
    PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
    return powerManager.isPowerSaveMode();
  }
}
