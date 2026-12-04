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

package com.google.android.accessibility.talkback.updatetasks;

import static com.google.android.accessibility.talkback.NotificationActivity.HELP_WEB_URL;
import static com.google.android.accessibility.talkback.TalkBackService.PREF_HAS_ONBOARDING_FINISHED;
import static com.google.android.accessibility.talkback.TalkBackService.PREF_HAS_TRAINING_FINISHED;
import static com.google.android.accessibility.talkback.permission.PermissionRequestActivity.PERMISSIONS;
import static com.google.android.accessibility.talkback.preference.PreferencesActivityUtils.GESTURE_CHANGE_NOTIFICATION_ID;
import static com.google.android.accessibility.talkback.preference.TalkBackPreferenceFilter.DISABLE_FREQUENT_UPDATE_UI;
import static com.google.android.accessibility.utils.PackageManagerUtils.TALKBACK_PACKAGE;
import static java.util.Arrays.stream;

import android.Manifest.permission;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.SharedPreferences.Editor;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManager.NameNotFoundException;
import android.content.res.Resources;
import android.os.Handler;
import android.text.TextUtils;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import com.google.android.accessibility.talkback.NotificationActivity;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.TalkBackService;
import com.google.android.accessibility.talkback.actor.FullScreenReadDialog;
import com.google.android.accessibility.talkback.focusmanagement.FocusProcessorForTapAndTouchExploration;
import com.google.android.accessibility.talkback.gesture.GesturePresetManager;
import com.google.android.accessibility.talkback.keyboard.KeyComboManager;
import com.google.android.accessibility.talkback.preference.GestureChangeNotificationActivity;
import com.google.android.accessibility.talkback.preference.PreferencesActivityUtils;
import com.google.android.accessibility.talkback.selector.SelectorController;
import com.google.android.accessibility.talkback.training.OnboardingInitiator;
import com.google.android.accessibility.talkback.utils.NotificationUtils;
import com.google.android.accessibility.talkback.utils.VerbosityPreferences;
import com.google.android.accessibility.utils.AccessibilityEventUtils;
import com.google.android.accessibility.utils.BuildVersionUtils;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.FormFactorUtils;
import com.google.android.accessibility.utils.SettingsUtils;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import java.util.ArrayList;
import java.util.List;

// TODO: Replace versionCode with versionName in TalkBackUpdateHelper.
/** Class provides Talkback update information */
public class TalkBackUpdateHelper {
  private static final String TAG = TalkBackUpdateHelper.class.getSimpleName();
  public static final String PREF_APP_VERSION = "app_version";
  public static final String PREF_APP_PREV_VERSION_NAME = "app_prev_version_name";

  /**
   * Harold one-shot flag for the 1.7 typing migration (D-25): stamped true in the same editor
   * commit as the migration's rewrite, whether or not a rewrite was needed, so the migration
   * can never run again even if version bookkeeping is ever reset.
   */
  private static final String PREF_HAROLD_TYPING_STANDARD_MIGRATION_DONE =
      "pref_harold_typing_standard_migration_done";

  /**
   * Harold one-shot flag for the 1.8 typing migration v2 (D-41). Deliberately distinct from
   * the 1.7 flag above: installs that already ran 1.7 have that flag stamped true, so a fix
   * keyed to it could never fire for them. Stamped true in the same editor commit as the v2
   * rewrite, whether or not a rewrite was needed.
   */
  private static final String PREF_HAROLD_TYPING_STANDARD_MIGRATION_V2_DONE =
      "pref_harold_typing_standard_migration_v2_done";

  /**
   * Harold one-shot flag for the 1.8 selector-clobber repair (D-40): stamped true in the
   * same editor commit as the repair, whether or not a restore was needed. The stamp is
   * load-bearing — after 1.8 a user may deliberately assign a selector meaning to a
   * three-finger swipe as an override on a preset, and the repair must never revisit
   * the question and undo that choice.
   */
  private static final String PREF_HAROLD_SELECTOR_CLOBBER_REPAIR_DONE =
      "pref_harold_selector_clobber_repair_done";

  /**
   * Harold one-shot flag for the 1.8 VoiceOver gesture-table migration (VO-1, Decision 24
   * as amended by D-40). Deliberately distinct from the typing flags above: this
   * migration keys on the recorded gesture preset, not on any single value. Stamped true
   * in the same editor commit as the migration's writes, whether or not the recorded
   * preset is VoiceOver Familiar, so the question is never revisited.
   */
  private static final String PREF_HAROLD_VOICEOVER_TABLE_MIGRATION_DONE =
      "pref_harold_voiceover_table_migration_done";

  /** The undefined previous version indicating that a user haven't upgraded TalkBack yet. */
  public static final int VERSION_CODE_UNKNOWN = -1;

  /** Time in milliseconds after initialization to delay the posting of TalkBack notifications. */
  private static final int NOTIFICATION_DELAY = 5000;

  /** Notification ID for the built-in gesture change notification. */
  private static final int BUILT_IN_GESTURE_CHANGE_NOTIFICATION_ID = 3;

  private static final int SIDE_TAP_REMOVED_CHANGE_NOTIFICATION_ID = 4;
  @VisibleForTesting static final int TALKBACK_UPDATED_NOTIFICATION_ID = 5;

  private final Handler handler = new Handler();
  private final List<Runnable> notificationRunnablePendingList = new ArrayList<>();

  private final TalkBackService service;
  private final NotificationManager notificationManager;
  private final SharedPreferences sharedPreferences;

  public TalkBackUpdateHelper(TalkBackService service) {
    this.service = service;
    notificationManager =
        (NotificationManager) this.service.getSystemService(Context.NOTIFICATION_SERVICE);
    sharedPreferences = SharedPreferencesUtils.getSharedPreferences(this.service);
  }

  public void checkUpdate() {

    showPendingNotifications();

    final int previousVersion = sharedPreferences.getInt(PREF_APP_VERSION, VERSION_CODE_UNKNOWN);
    String previousVersionName =
        sharedPreferences.getString(PREF_APP_PREV_VERSION_NAME, /* defValue= */ null);

    final PackageManager pm = service.getPackageManager();
    final int currentVersion;

    final PackageInfo packageInfo;
    try {
      packageInfo = pm.getPackageInfo(service.getPackageName(), 0);
      currentVersion = packageInfo.versionCode;
    } catch (NameNotFoundException e) {
      e.printStackTrace();
      return;
    }

    if (previousVersion == currentVersion) {
      return;
    }

    final Editor editor = sharedPreferences.edit();
    editor.putInt(PREF_APP_VERSION, currentVersion);
    editor.putString(PREF_APP_PREV_VERSION_NAME, packageInfo.versionName);

    // Revision 74 changes the gesture model added in revision 68.
    if ((previousVersion >= 68) && (previousVersion < 74)) {
      notifyUserOfGestureChanges();
    }

    // Revision 84 combines the TalkBack and continuous reading breakout
    // menus. References to the continuous reading menu are silently
    // remapped to the local breakout menu.
    if (previousVersion < 84) {
      remapContinuousReadingMenu();
    }

    // Revision 90 removes the "shake to read" checkbox preference and
    // replaces it with a list preference of shake velocity thresholds that
    // includes a default "Off" option.
    if (previousVersion < 90) {
      remapShakeToReadPref();
    }

    // Revision 97 moved granularity selection into a local context menu, so
    // the up-then-down and down-then-up gestures were remapped to help
    // users navigate past groups of things, like web content and lists.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 97)) {
      notifyUserOfBuiltInGestureChanges();
    }

    // TalkBack 4.5 changes the default up and down gestures to prev/next navigation setting.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && previousVersion < 40500000) {
      notifyUserOfBuiltInGestureChanges45();
    }

    // TalkBack 5.2 adds verbosity presets.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && previousVersion < 50200000) {
      copyVerbosityActivePrefsToPresetCustom(editor);
    }

    // TalkBack 6.2 changes dump event settings.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 60200000)) {
      remapDumpEventPref();
    }

    // TalkBack 8.1 remaps legacy pref values for revision 97 and the version is based on the
    // current config from cl/260661171.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 60103761)) {
      remapUpDownGestures();
      notifyUserThatSideTapShortcutsRemoved();
    }

    // TalkBack 9.1 assigns more gestures for selector and reassigns the default values of selector
    // items.
    if (previousVersion != VERSION_CODE_UNKNOWN && previousVersion < 60111894) {
      SelectorController.resetSelectorPreferences(service);
    }

    if (FormFactorUtils.isAndroidWear()) {
      // TalkBack wear 12.1, Reset Log Level to default
      // The final version is talkback_12.1_wear3_RC00.
      if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 60121543)) {
        editor.remove(service.getString(R.string.pref_log_level_key));
        PreferencesActivityUtils.removeEditingKey(service.getApplicationContext());
      }
    } else {
      // TalkBack 12.2, Reset Log Level to default
      // 12.2.0.442723463 (talkback_12.2_4_RC04)
      if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 60123270)) {
        editor.remove(service.getString(R.string.pref_log_level_key));
        PreferencesActivityUtils.removeEditingKey(service.getApplicationContext());
      }
    }

    if (FormFactorUtils.isAndroidWear()) {
      // TalkBack wear 12.x, Reset voice command function to default (off)
      // The final version is talkback_12.1_wear3_RC00.
      if (previousVersion < 60121543) {
        editor.remove(
            service.getString(R.string.pref_show_context_menu_voice_commands_setting_key));
        editor.remove(service.getString(R.string.pref_shortcut_right_and_up_key));
      }
    }

    if (!FormFactorUtils.isAndroidWear()) {
      // TalkBack 13.0, activate the window transition delay reduction
      // 13.0.0.451114697 (talkback_13.0.1_RC05)
      if (previousVersion < 60124962) {
        if (FeatureSupport.supportsServiceControlOfGlobalAnimations()
            && sharedPreferences.contains(
                service.getString(R.string.pref_reduce_window_delay_key))) {
          // The turn-off animation feature is enabled by default in 13.0. But it needs extra
          // configuration to activate it by disabling animation for devices running on Pre-Android
          // T. For migration the devices which update to Android T before updating to Android 13,
          // we will turn on the feature, too.
          editor.remove(service.getString(R.string.pref_reduce_window_delay_key));
        }
      }
    }

    // Check upgrade from 13.0.1_RC12
    if (previousVersion < 60125046 && previousVersion >= 60124962) {
      if (BuildVersionUtils.isAtLeastT() && SettingsUtils.isAnimationDisabled(service)) {
        // Resume animation unconditionally
        service.setAnimationScale(1);
        if (sharedPreferences.contains(
            service.getString(R.string.pref_previous_global_window_animation_scale_key))) {
          editor
              .remove(service.getString(R.string.pref_previous_global_window_animation_scale_key))
              .apply();
        }
      }
    }

    // Check upgrade from 13.0.0.476250252 wear (talkback_13.0_wear_2_RC01) or prior to the version
    if (FormFactorUtils.isAndroidWear()) {
      if (previousVersion <= 60127376) {
        // Resets to default since the capital_letters doesn't support to set by the user in the
        // wear.
        SharedPreferencesUtils.putStringPref(
            sharedPreferences,
            service.getResources(),
            R.string.pref_capital_letters_key,
            service.getString(R.string.pref_capital_letters_default));

        // Resets to default since these gestures don't support in the wear.
        SharedPreferencesUtils.putStringPref(
            sharedPreferences,
            service.getResources(),
            R.string.pref_shortcut_2finger_3tap_hold_key,
            service.getString(R.string.pref_shortcut_2finger_3tap_hold_default));

        if (previousVersion != VERSION_CODE_UNKNOWN) {
          notifyGestureChange(
              R.string.default_action_changed_details,
              BUILT_IN_GESTURE_CHANGE_NOTIFICATION_ID,
              R.string.talkback_built_in_gesture_open_url,
              HELP_WEB_URL);
        }
      }

      // Check upgrade from 14.0.0.559398617 wear
      if (previousVersion != VERSION_CODE_UNKNOWN && previousVersion < 60133190) {
        // It represents that it is a user from old version. We regard it as that they already
        // finished the tutorial by default.
        sharedPreferences.edit().putBoolean(PREF_HAS_TRAINING_FINISHED, true).apply();
      }
    }

    // Show the continuous reading dialog again after talkback 14.2 because it includes new
    // information on volume control.
    // TODO: b/315045023 - Use constants for version code in TalkBackUpdateHelper.
    if (previousVersion != VERSION_CODE_UNKNOWN && previousVersion < 60134318) {
      FullScreenReadDialog.removeLegacyShowDialogPreference(service);
    }

    // TODO: If update user is real TalkBack user, the update user won't see tutorial.
    // Hide "Speak all progress updates" when updating to 15.0
    if (previousVersion != VERSION_CODE_UNKNOWN) {
      editor
          .putBoolean(PREF_HAS_TRAINING_FINISHED, true)
          .remove(PREF_HAS_ONBOARDING_FINISHED)
          .apply();
      if (DISABLE_FREQUENT_UPDATE_UI) {
        sharedPreferences
            .edit()
            .remove(service.getString(R.string.pref_allow_frequent_content_change_announcement_key))
            .apply();
      }
      // Set speak punctuation verbosity All if the legacy preference was enabled.
      final boolean speakPunctuationLegacy =
          sharedPreferences.getBoolean(service.getString(R.string.pref_punctuation_key), false);
      if (speakPunctuationLegacy) {
        String[] punctuationValues =
            service.getResources().getStringArray(R.array.pref_punctuation_values);
        sharedPreferences
            .edit()
            .putString(service.getString(R.string.pref_punctuation_verbosity), punctuationValues[0])
            .putBoolean(service.getString(R.string.pref_punctuation_key), false)
            .apply();
      }
      // Disabled show water settings for genuine update users.
      if ((SharedPreferencesUtils.getFloatFromStringPref(
                  sharedPreferences,
                  service.getResources(),
                  R.string.pref_speech_rate_key,
                  R.string.pref_speech_rate_default)
              > Float.parseFloat(service.getString(R.string.pref_speech_rate_default))
          || sharedPreferences.getBoolean(
              service.getString(R.string.has_training_page_switched), false))) {
        sharedPreferences
            .edit()
            .putBoolean(service.getString(R.string.pref_show_exit_watermark_key), false)
            .apply();
      }
    }

    // Harold 1.7 corrects the typing confirmation default to Standard Typing (D-25), but
    // stored values win on existing installs: an install upgraded from 1.6 or earlier may
    // still hold the old stored Touch Typing value. Reset that one stored value, exactly once.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 8)) {
      migrateTypingConfirmationToStandard(editor);
    }

    // Harold 1.8 typing migration v2 (D-41): the 1.7 migration above rewrote only a stored
    // "1", on the assumption that a stored "2" (Direct Touch Typing) could only have been
    // chosen deliberately. That assumption failed on the user's install — lift-to-type
    // survived the 1.7 update — so v2 rewrites a stored "1" OR "2" to Standard Typing,
    // exactly once, under its own flag: installs that already stamped the 1.7 flag are
    // reachable only through this new gate. The 1.7 block stays as shipped; it serves
    // upgraders from before 1.7, whose installs have not stamped anything yet.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 9)) {
      migrateTypingConfirmationToStandardV2(editor);
    }

    // Harold 1.8 repairs the gesture rows the TalkBack 9.1 selector block above rewrites
    // on every Harold update (D-40): its assignSelectorShortcuts step writes the
    // TalkBack meanings over the applied preset's three-finger swipe rows. Restore any
    // row still holding the selector-written value to the recorded preset's value,
    // exactly once. (From 1.8 the selector step itself is guarded and seeds only
    // unassigned keys, so the damage cannot recur; this block is for the rows already
    // rewritten by earlier updates.)
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 9)) {
      repairSelectorClobberedGestures(editor);
    }

    // Harold 1.8 VoiceOver gesture-table migration (VO-1): through 1.7 the VoiceOver
    // Familiar column equalled the Hybrid column (flag M-1), so an install whose
    // recorded preset is VoiceOver Familiar still holds the old shared-table
    // assignments. Queue the new VoiceOver column row by row, preserving any live value
    // that differs from the old shared table — a deliberate override survives the table
    // swap (D-40 item 5). The selector reset earlier in this ladder commits its own
    // writes as it runs, so the migration reads post-ladder state; the two set-0
    // three-finger values that reset overwrites are recognized inside
    // GesturePresetManager and are never preserved as overrides.
    if ((previousVersion != VERSION_CODE_UNKNOWN) && (previousVersion < 9)) {
      migrateVoiceOverGestureTable(editor);
    }

    notifyTalkBackUpdatedIfNeeded(previousVersion);

    // Update key combo model.
    KeyComboManager keyComboManager = service.getKeyComboManager();
    if (keyComboManager != null) {
      keyComboManager.getKeyComboModel().updateVersion(previousVersion);
    }

    TalkBackUpdateManager talkBackUpdateManager = new TalkBackUpdateManager();
    talkBackUpdateManager.startMigration(packageInfo.versionName, previousVersionName);

    editor.apply();
  }

  /**
   * Adds the notification to the pending list for later flushing.
   *
   * @param notification The notification to show.
   * @param notificationId The notification id.
   */
  private void addNotificationToPendingList(Notification notification, int notificationId) {
    NotificationPosterRunnable runnable =
        new NotificationPosterRunnable(notification, notificationId);
    notificationRunnablePendingList.add(runnable);
  }

  /** Flushes the pending notifications. */
  public void flushPendingNotification() {
    notificationRunnablePendingList.forEach(
        runnable -> handler.postDelayed(runnable, NOTIFICATION_DELAY));
    notificationRunnablePendingList.clear();
  }

  /**
   * Changes to use one single pref as dump event bit mask instead of having one pref per event
   * type.
   */
  private void remapDumpEventPref() {
    Resources resources = service.getResources();
    int[] eventTypes = AccessibilityEventUtils.getAllEventTypes();

    int eventDumpMask = 0;
    Editor editor = sharedPreferences.edit();

    for (int eventType : eventTypes) {
      String prefKey = resources.getString(R.string.pref_dump_event_key_prefix, eventType);
      if (sharedPreferences.getBoolean(prefKey, false)) {
        eventDumpMask |= eventType;
      }
      editor.remove(prefKey);
    }

    if (eventDumpMask != 0) {
      editor.putInt(resources.getString(R.string.pref_dump_event_mask_key), eventDumpMask);
    }

    editor.apply();
  }

  /** Copies preferences from the old preference keys, to preference keys for preset "custom". */
  private void copyVerbosityActivePrefsToPresetCustom(SharedPreferences.Editor editor) {
    Resources resources = service.getResources();
    String presetName = resources.getString(R.string.pref_verbosity_preset_value_custom);

    // Copy boolean preferences.
    copyPreferenceBoolean(
        editor, presetName, R.string.pref_a11y_hints_key, R.bool.pref_a11y_hints_default);
    copyPreferenceBoolean(
        editor,
        presetName,
        R.string.pref_speak_container_element_positions_key,
        R.bool.pref_speak_container_element_positions_default);
    copyPreferenceBoolean(
        editor, presetName, R.string.pref_speak_roles_key, R.bool.pref_speak_roles_default);
    copyPreferenceBoolean(
        editor,
        presetName,
        R.string.pref_speak_system_window_titles_key,
        R.bool.pref_speak_system_window_titles_default);
    copyPreferenceBoolean(
        editor,
        presetName,
        R.string.pref_phonetic_letters_key,
        R.bool.pref_phonetic_letters_default);
    copyPreferenceBoolean(
        editor, presetName, R.string.pref_intonation_key, R.bool.pref_intonation_default);
    copyPreferenceBoolean(
        editor, presetName, R.string.pref_screenoff_key, R.bool.pref_screenoff_default);

    // Copy string preferences.
    copyPreferenceString(
        editor,
        presetName,
        R.string.pref_keyboard_echo_on_screen_key,
        R.string.pref_keyboard_echo_default);

    // Set preset to custom.
    editor.putString(
        resources.getString(R.string.pref_verbosity_preset_key),
        resources.getString(R.string.pref_verbosity_preset_value_custom));
  }

  private void copyPreferenceBoolean(
      SharedPreferences.Editor editor, String presetName, int prefKeyId, int prefDefaultId) {
    Resources resources = service.getResources();
    String key = resources.getString(prefKeyId);
    boolean valueDefault = resources.getBoolean(prefDefaultId);
    boolean value = sharedPreferences.getBoolean(key, valueDefault);
    String keyForVerbosity = VerbosityPreferences.toVerbosityPrefKey(presetName, key);
    editor.putBoolean(keyForVerbosity, value);
  }

  private void copyPreferenceString(
      SharedPreferences.Editor editor, String presetName, int prefKeyId, int prefDefaultId) {
    Resources resources = service.getResources();
    String key = resources.getString(prefKeyId);
    String valueDefault = resources.getString(prefDefaultId);
    String value = sharedPreferences.getString(key, valueDefault);
    String keyForVerbosity = VerbosityPreferences.toVerbosityPrefKey(presetName, key);
    editor.putString(keyForVerbosity, value);
  }

  /**
   * Harold 1.7 one-time typing migration (D-25): rewrites the stored typing confirmation only
   * when it holds the exact old Touch Typing value "1" ({@code typing_type_lift_to_type}),
   * replacing it with Standard Typing "0" ({@code typing_type_double_tap}). A stored "2"
   * (Direct Touch Typing) can only have been chosen deliberately and is left untouched, as is
   * an absent key, which the corrected default already governs. The one-shot flag is stamped
   * into the same editor commit whether or not a rewrite was needed, so the question is never
   * revisited. Note, this method does not commit the Editor.
   */
  private void migrateTypingConfirmationToStandard(Editor editor) {
    if (sharedPreferences.getBoolean(PREF_HAROLD_TYPING_STANDARD_MIGRATION_DONE, false)) {
      return;
    }
    final String typingKey = service.getString(R.string.pref_typing_confirmation_key);
    if (service
        .getString(R.string.typing_type_lift_to_type)
        .equals(sharedPreferences.getString(typingKey, /* defValue= */ null))) {
      editor.putString(typingKey, service.getString(R.string.typing_type_double_tap));
    }
    editor.putBoolean(PREF_HAROLD_TYPING_STANDARD_MIGRATION_DONE, true);
  }

  /**
   * Harold 1.8 one-time typing migration v2 (D-41): rewrites the stored typing confirmation
   * when it holds either lift value — "1" ({@code typing_type_lift_to_type}, Touch Typing) or
   * "2" ({@link FocusProcessorForTapAndTouchExploration#FORCE_LIFT_TO_TYPE_ON_IME}, Direct
   * Touch Typing) — replacing it with Standard Typing "0" ({@code typing_type_double_tap}).
   * Standard Typing is Harold's required mode on the user's phone, and the 1.7 migration's
   * narrower scope is the gap this closes. There is no {@code typing_type_*} string resource
   * for the "2" encoding — it exists only as a literal item of {@code
   * pref_typing_types_talkback_values} — so that value is matched through its canonical
   * constant. The v2 one-shot flag is stamped into the same editor commit whether or not a
   * rewrite was needed, so the question is never revisited. Note, this method does not
   * commit the Editor.
   */
  private void migrateTypingConfirmationToStandardV2(Editor editor) {
    if (sharedPreferences.getBoolean(PREF_HAROLD_TYPING_STANDARD_MIGRATION_V2_DONE, false)) {
      return;
    }
    final String typingKey = service.getString(R.string.pref_typing_confirmation_key);
    final String storedValue = sharedPreferences.getString(typingKey, /* defValue= */ null);
    if (service.getString(R.string.typing_type_lift_to_type).equals(storedValue)
        || String.valueOf(FocusProcessorForTapAndTouchExploration.FORCE_LIFT_TO_TYPE_ON_IME)
            .equals(storedValue)) {
      editor.putString(typingKey, service.getString(R.string.typing_type_double_tap));
    }
    editor.putBoolean(PREF_HAROLD_TYPING_STANDARD_MIGRATION_V2_DONE, true);
  }

  /**
   * Harold 1.8 one-time repair (D-40): restores the gesture-assignment rows the
   * upstream TalkBack 9.1 selector step ({@code SelectorController.assignSelectorShortcuts},
   * reached from this ladder on every Harold update) rewrote with the TalkBack meanings.
   * The repair is driven by the selector step's own arrays, so it covers exactly the keys
   * that step writes: for each, if the stored gesture-set-0 value still equals the
   * selector-written value AND the recorded preset's table assigns that key a different
   * action, the preset's action is restored. Only the exact selector-written value is
   * treated as damage — any other stored value is the user's own assignment (a preset
   * application or a deliberate override) and is left untouched, and where the recorded
   * preset is TalkBack Familiar the selector values ARE the preset's values, so nothing
   * is written. Gesture set 1 is never read: the selector step writes only the raw
   * (set-0) keys. The one-shot flag is stamped into the same editor commit whether or
   * not a restore was needed, so the question is never revisited. Note, this method
   * does not commit the Editor.
   */
  private void repairSelectorClobberedGestures(Editor editor) {
    if (sharedPreferences.getBoolean(PREF_HAROLD_SELECTOR_CLOBBER_REPAIR_DONE, false)) {
      return;
    }
    final String recordedPreset =
        sharedPreferences.getString(
            service.getString(R.string.pref_harold_gesture_preset_key),
            service.getString(R.string.pref_harold_gesture_preset_default));
    final String[] selectorGestures =
        service.getResources().getStringArray(R.array.initial_selector_gestures);
    final String[] selectorValues =
        service.getResources().getStringArray(R.array.selector_shortcut_values);
    if (selectorGestures.length == selectorValues.length) {
      for (int i = 0; i < selectorGestures.length; i++) {
        final String presetAction =
            GesturePresetManager.getPresetActionForPrefKey(
                service, recordedPreset, selectorGestures[i]);
        if (presetAction != null
            && !presetAction.equals(selectorValues[i])
            && selectorValues[i].equals(
                sharedPreferences.getString(selectorGestures[i], /* defValue= */ null))) {
          editor.putString(selectorGestures[i], presetAction);
        }
      }
    }
    editor.putBoolean(PREF_HAROLD_SELECTOR_CLOBBER_REPAIR_DONE, true);
  }

  /**
   * Harold 1.8 one-time VoiceOver gesture-table migration (VO-1, Decision 24, as amended
   * by D-40 item 5): if the recorded gesture preset is VoiceOver Familiar, queues the
   * 1.8 VoiceOver column into the stored assignments row by row — see {@link
   * GesturePresetManager#migrateVoiceOverAssignments} for the row rule (old shared-table
   * values move; deliberate overrides are preserved; the update ladder's own selector
   * writes are never mistaken for overrides). The one-shot flag is stamped into the same
   * editor commit whether or not the recorded preset is VoiceOver, so the question is
   * never revisited. Note, this method does not commit the Editor.
   */
  private void migrateVoiceOverGestureTable(Editor editor) {
    if (sharedPreferences.getBoolean(PREF_HAROLD_VOICEOVER_TABLE_MIGRATION_DONE, false)) {
      return;
    }
    GesturePresetManager.migrateVoiceOverAssignments(service, sharedPreferences, editor);
    editor.putBoolean(PREF_HAROLD_VOICEOVER_TABLE_MIGRATION_DONE, true);
  }

  private void notifyUserThatSideTapShortcutsRemoved() {

    // Only show notification if shake or side-tap were enabled.
    Resources resources = service.getResources();
    boolean enabled =
        !sharedPreferences
            .getString(
                resources.getString(R.string.pref_shortcut_single_tap_key),
                resources.getString(R.string.pref_shortcut_single_tap_default))
            .equals(resources.getString(R.string.shortcut_value_unassigned));
    enabled |=
        !sharedPreferences
            .getString(
                resources.getString(R.string.pref_shortcut_double_tap_key),
                resources.getString(R.string.pref_shortcut_double_tap_default))
            .equals(resources.getString(R.string.shortcut_value_unassigned));
    enabled |=
        (0
            < SharedPreferencesUtils.getIntFromStringPref(
                sharedPreferences,
                resources,
                R.string.pref_shake_to_read_threshold_key,
                R.string.pref_shake_to_read_threshold_default));
    if (!enabled) {
      return;
    }

    notifyGestureChange(
        R.string.side_tap_shortcuts_removed_details, SIDE_TAP_REMOVED_CHANGE_NOTIFICATION_ID);
  }

  private void showPendingNotifications() {
    // Revision 74 changes the gesture model for Jelly Bean and above.
    // This flag is used to ensure they accept the notification of this
    // change.
    final boolean userMustAcceptGestureChange =
        sharedPreferences.getBoolean(
            service.getString(R.string.pref_must_accept_gesture_change_notification), false);

    if (userMustAcceptGestureChange) {
      // Build the intent for when the notification is clicked.
      final Intent notificationIntent =
          new Intent(service, GestureChangeNotificationActivity.class);
      notificationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      notificationIntent.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
      notificationIntent.setPackage(TALKBACK_PACKAGE);

      addNotificationToPendingList(
          buildGestureChangeNotification(notificationIntent), GESTURE_CHANGE_NOTIFICATION_ID);
    }
  }

  /**
   * Persists old default gestures (or preserves explicit user-defined gestures) and posts the
   * gesture change notification.
   */
  private void notifyUserOfGestureChanges() {
    final Editor editor = sharedPreferences.edit();

    // Manually persist old defaults until the user acknowledges the change.
    deprecateStringPreference(
        editor,
        R.string.pref_shortcut_down_and_left_key,
        R.string.pref_deprecated_shortcut_down_and_left_default);
    deprecateStringPreference(
        editor,
        R.string.pref_shortcut_down_and_right_key,
        R.string.pref_deprecated_shortcut_down_and_right_default);
    deprecateStringPreference(
        editor,
        R.string.pref_shortcut_up_and_left_key,
        R.string.pref_deprecated_shortcut_up_and_left_default);
    deprecateStringPreference(
        editor,
        R.string.pref_shortcut_up_and_right_key,
        R.string.pref_deprecated_shortcut_up_and_right_default);

    // Flag that this user needs to get through the notification flow.
    editor.putBoolean(
        service.getString(R.string.pref_must_accept_gesture_change_notification), true);

    editor.apply();

    // Build the intent for when the notification is clicked.
    final Intent notificationIntent = new Intent(service, GestureChangeNotificationActivity.class);
    notificationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    notificationIntent.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
    notificationIntent.setPackage(TALKBACK_PACKAGE);

    addNotificationToPendingList(
        buildGestureChangeNotification(notificationIntent), GESTURE_CHANGE_NOTIFICATION_ID);
  }

  private void notifyUserOfBuiltInGestureChanges() {
    notifyGestureChange(
        R.string.talkback_built_in_gesture_change_details, BUILT_IN_GESTURE_CHANGE_NOTIFICATION_ID);
  }

  private void notifyUserOfBuiltInGestureChanges45() {
    // Expected behavior:
    // 1. If user has changed neither up nor down: clear both prefs (reset to default).
    //    User will see a change only in this case, so present a notification.
    // 2. If user has changed either setting, make sure that the gesture behavior stays the
    //    same (even if the user has changed one gesture and not the other).

    // Set the up and down gestures to the old defaults if the user hasn't modified them yet.
    final Editor editor = sharedPreferences.edit();
    deprecateStringPreference(
        editor, R.string.pref_shortcut_up_key, R.string.pref_deprecated_shortcut_up);
    deprecateStringPreference(
        editor, R.string.pref_shortcut_down_key, R.string.pref_deprecated_shortcut_down);
    editor.apply();

    // Are the preferences both equal to the old default?
    String upPrefKey = service.getString(R.string.pref_shortcut_up_key);
    String downPrefKey = service.getString(R.string.pref_shortcut_down_key);
    String upPrefDeprecated = service.getString(R.string.pref_deprecated_shortcut_up);
    String downPrefDeprecated = service.getString(R.string.pref_deprecated_shortcut_down);

    // Only reset prefs if the user has changed at least one of them to a non-default value.
    boolean prefsMatchDeprecated =
        upPrefDeprecated.equals(sharedPreferences.getString(upPrefKey, null))
            && downPrefDeprecated.equals(sharedPreferences.getString(downPrefKey, null));
    if (prefsMatchDeprecated) {
      editor.remove(upPrefKey);
      editor.remove(downPrefKey);
      editor.apply();

      notifyGestureChange(
          R.string.talkback_built_in_gesture_change_details_45,
          BUILT_IN_GESTURE_CHANGE_NOTIFICATION_ID);
    }
  }

  private Notification buildGestureChangeNotification(Intent clickIntent) {
    final PendingIntent pendingIntent =
        PendingIntent.getActivity(
            service,
            0,
            clickIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

    final String ticker = service.getString(R.string.notification_title_talkback_gestures_changed);
    final String contentTitle =
        service.getString(R.string.notification_title_talkback_gestures_changed);
    final String contentText =
        service.getString(R.string.notification_message_talkback_gestures_changed);
    return NotificationUtils.createNotification(
        service, ticker, contentTitle, contentText, pendingIntent);
  }

  /**
   * Posts a notification to notify default gestures are changed and starts {@link
   * NotificationActivity} to shows a notification dialog when the notification is clicked.
   *
   * @param messageResId A string resource ID of message to show in the notification dialog.
   * @param notificationId An identifier of this notification.
   */
  private void notifyGestureChange(int messageResId, int notificationId) {
    notifyGestureChange(messageResId, notificationId, android.R.string.ok, null);
  }

  /**
   * Posts a notification to notify default gestures are changed and starts {@link
   * NotificationActivity} to shows a notification dialog when the notification is clicked.
   *
   * @param messageResId A string resource ID of message to show in the notification dialog.
   * @param notificationId An identifier of this notification.
   * @param buttonTextResId The text id in the button of this notification.
   * @param url The url to launch web from the button in this notification.
   */
  private void notifyGestureChange(
      int messageResId, int notificationId, int buttonTextResId, @Nullable String url) {
    // Build the intent to run NotificationActivity when the notification is clicked.
    final Intent notificationIntent =
        NotificationActivity.createStartIntent(
            service,
            R.string.notification_title_talkback_gestures_changed,
            messageResId,
            notificationId,
            buttonTextResId,
            url);

    // Build notification, and run it after a delay.
    addNotificationToPendingList(
        buildGestureChangeNotification(notificationIntent), notificationId);
  }

  /**
   * Persist an old default String preference that the user has set or, if none, the old default
   * value. Note, this method does not commit the Editor.
   *
   * @param editor The Editor for the given SharedPreferences
   * @param resIdPrefKey The resource ID of the preference key to update
   * @param deprecatedDefaultResId The old default value for the preference
   */
  private void deprecateStringPreference(
      Editor editor, int resIdPrefKey, int deprecatedDefaultResId) {
    final String key = service.getString(resIdPrefKey);
    final String oldDefault = service.getString(deprecatedDefaultResId);
    final String userSetOrOldDefault = sharedPreferences.getString(key, oldDefault);

    editor.putString(key, userSetOrOldDefault);
  }

  /**
   * Replaces any user-defined gesture mappings that reference the continuous reading menu with the
   * local breakout menu.
   */
  private void remapContinuousReadingMenu() {
    final Editor editor = sharedPreferences.edit();
    final String targetValue = "READ_ALL_BREAKOUT";
    final String replaceValue = "LOCAL_BREAKOUT";
    final int[] gestureKeys = {
      R.string.pref_shortcut_down_and_left_key,
      R.string.pref_shortcut_down_and_right_key,
      R.string.pref_shortcut_left_and_down_key,
      R.string.pref_shortcut_left_and_up_key,
      R.string.pref_shortcut_right_and_down_key,
      R.string.pref_shortcut_right_and_up_key,
      R.string.pref_shortcut_up_and_left_key,
      R.string.pref_shortcut_up_and_right_key
    };

    for (int key : gestureKeys) {
      final String prefKey = service.getString(key);
      if (sharedPreferences.getString(prefKey, "").equals(targetValue)) {
        editor.putString(prefKey, replaceValue);
      }
    }

    editor.apply();
  }

  /**
   * Handles the conversion from the check box preference to the list preference for the shake to
   * read feature. Users who have previously enabled the shake to read feature will be switched to
   * the medium velocity threshold.
   */
  private void remapShakeToReadPref() {
    final boolean oldPrefOn =
        SharedPreferencesUtils.getBooleanPref(
            sharedPreferences,
            service.getResources(),
            R.string.pref_shake_to_read_key,
            R.bool.pref_shake_to_read_default);

    if (oldPrefOn) {
      final Editor editor = sharedPreferences.edit();
      editor.putString(
          service.getString(R.string.pref_shake_to_read_threshold_key),
          service.getString(R.string.pref_shake_to_read_threshold_conversion_default));
      editor.putBoolean(service.getString(R.string.pref_shake_to_read_key), false);
      editor.apply();
    }
  }

  /**
   * Revision 97 re-defines the default action of the up-then-down and down-then-up gestures, and
   * uses runtime logic to convert old to new gestures. This update removes the runtime logic, and
   * remaps legacy actions to up-then-down and down-then-up if user doesn't change these values.
   */
  private void remapUpDownGestures() {
    String shortcutUpAndDownKey = service.getString(R.string.pref_shortcut_up_and_down_key);
    String shortcutDownAndUpKey = service.getString(R.string.pref_shortcut_down_and_up_key);
    boolean hasPrefDefaultUpAndDownKey = sharedPreferences.contains(shortcutUpAndDownKey);
    boolean hasPrefDefaultDownAndUpKey = sharedPreferences.contains(shortcutDownAndUpKey);

    if (hasPrefDefaultUpAndDownKey && hasPrefDefaultDownAndUpKey) {
      return;
    }

    // Gets legacy pref key before Revision 97
    if (sharedPreferences.contains(
        service.getString(R.string.pref_two_part_vertical_gestures_key))) {
      String pref =
          sharedPreferences.getString(
              service.getString(R.string.pref_two_part_vertical_gestures_key),
              service.getString(R.string.value_two_part_vertical_gestures_jump));
      if (pref.equals(service.getString(R.string.value_two_part_vertical_gestures_jump))) {
        if (!hasPrefDefaultUpAndDownKey) {
          LogUtils.d(TAG, "update up-then-down gesture value from legacy jump pref.");
          sharedPreferences
              .edit()
              .putString(
                  shortcutUpAndDownKey, service.getString(R.string.shortcut_value_first_in_screen))
              .apply();
        }
        if (!hasPrefDefaultDownAndUpKey) {
          LogUtils.d(TAG, "update down-then-up gesture value from legacy jump pref.");
          sharedPreferences
              .edit()
              .putString(
                  shortcutDownAndUpKey, service.getString(R.string.shortcut_value_last_in_screen))
              .apply();
        }
      } else if (pref.equals(service.getString(R.string.value_two_part_vertical_gestures_cycle))) {
        if (!hasPrefDefaultUpAndDownKey) {
          LogUtils.d(TAG, "update up-then-down gesture value from legacy cycle pref.");
          sharedPreferences
              .edit()
              .putString(
                  shortcutUpAndDownKey,
                  service.getString(R.string.shortcut_value_previous_granularity))
              .apply();
        }
        if (!hasPrefDefaultDownAndUpKey) {
          LogUtils.d(TAG, "update down-then-up gesture value from legacy cycle pref.");
          SharedPreferencesUtils.putStringPref(
              sharedPreferences,
              shortcutDownAndUpKey,
              service.getString(R.string.shortcut_value_next_granularity));
        }
      }
    }
  }

  /**
   * Posts a notification to notify TalkBack has been updated, and redirects to the onboarding page.
   */
  private void notifyTalkBackUpdatedIfNeeded(int previousVersion) {
    if (FormFactorUtils.isAndroidTv()) {
      return;
    }

    if (FormFactorUtils.isAndroidWear()) {
      notifyTalkBackUpdatedOnWearIfNeeded(previousVersion);
      return;
    }

    notifyTalkBackUpdatedDefaultIfNeeded(previousVersion);
  }

  private void notifyTalkBackUpdatedDefaultIfNeeded(int previousVersion) {
    if (previousVersion == VERSION_CODE_UNKNOWN
        // Don't post the update notification if there is onboarding for the update and hasn't been
        // shown.
        || !OnboardingInitiator.hasOnboardingForNewFeaturesBeenShown(
            SharedPreferencesUtils.getSharedPreferences(service), service)) {
      return;
    }

    addNotificationToPendingList(
        NotificationUtils.createNotification(
            service,
            service.getString(R.string.talkback_updated_notification_title),
            service.getString(R.string.talkback_updated_notification_title),
            /* content= */ null,
            /* pendingIntent= */ null,
            /* autoCancel= */ true),
        TALKBACK_UPDATED_NOTIFICATION_ID);
  }

  // TODO: Replace versionCode with versionName in TalkBackUpdateHelper.
  // the version code for talkback_wear_14.1_RC06
  private static final int VERSION_CODE_WEAR_14_1 = 622776723;

  private void notifyTalkBackUpdatedOnWearIfNeeded(int previousVersion) {
    if (previousVersion == VERSION_CODE_UNKNOWN || previousVersion >= VERSION_CODE_WEAR_14_1) {
      return;
    }

    Intent intent =
        NotificationActivity.createStartIntent(
            service,
            R.string.wear_new_feature_page_title,
            R.string.wear_new_feature_page_content,
            Integer.MIN_VALUE,
            R.string.wear_new_feature_page_button_content_description,
            /* url= */ null);

    PendingIntent pendingIntent =
        PendingIntent.getActivity(
            service,
            /* requestCode= */ 0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

    addNotificationToPendingList(
        NotificationUtils.createNotification(
            service,
            service.getString(R.string.talkback_updated_notification_title),
            service.getString(R.string.talkback_updated_notification_title),
            service.getString(R.string.talkback_updated_notification_content),
            pendingIntent,
            /* autoCancel= */ true),
        TALKBACK_UPDATED_NOTIFICATION_ID);
  }

  /**
   * Runnable used for posting notifications to the {@link NotificationManager} after a short delay.
   */
  private class NotificationPosterRunnable implements Runnable {
    private final Notification notification;
    private final int id;

    NotificationPosterRunnable(Notification n, int id) {
      notification = n;
      this.id = id;
    }

    @Override
    public void run() {
      if (NotificationUtils.hasPostNotificationPermission(service)) {
        notificationManager.notify(id, notification);
      } else {
        NotificationUtils.requestPostNotificationPermissionIfNeeded(
            service,
            new BroadcastReceiver() {
              @Override
              public void onReceive(Context context, Intent intent) {
                String[] permissions = intent.getStringArrayExtra(PERMISSIONS);
                boolean requestPostNotificationPermission =
                    stream(permissions)
                        .anyMatch(p -> TextUtils.equals(p, permission.POST_NOTIFICATIONS));

                if (requestPostNotificationPermission) {
                  context.unregisterReceiver(this);
                  if (NotificationUtils.hasPostNotificationPermission(context)) {
                    notificationManager.notify(id, notification);
                  }
                }
              }
            });
      }
    }
  }
}
