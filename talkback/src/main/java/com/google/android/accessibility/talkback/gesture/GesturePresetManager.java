/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.accessibility.talkback.gesture;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import androidx.annotation.StringRes;
import com.google.android.accessibility.talkback.R;

/**
 * HAROLD (layer 4, Batch M): the gesture presets — Harold Hybrid, TalkBack Familiar and
 * VoiceOver Familiar (the gesture map's "Presets" section).
 *
 * <p>A preset is a <b>complete write</b> of the {@code pref_shortcut_*} key set: {@link
 * #applyPreset} writes every key in {@link #PRESET_TABLE}, for both gesture sets, plus
 * the Back-mode preference (the presets' one cross-page value: TalkBack Familiar needs
 * the angle door live for its down-then-left Back binding to work, because {@link
 * GestureShortcutMapping} gates that binding on the Back-mode preference), plus the
 * recorded preset key itself — all in one editor transaction, so a preset can never
 * land half-applied. {@link GestureShortcutMapping} reloads its map on any preference
 * change, so an application takes effect live.
 *
 * <p>The table's key set equals the {@code TalkBackGesture} enum's key set exactly (54
 * keys; verified at staging time against the enum, the {@code pref_shortcut_keys}
 * array, and both {@code donottranslate.xml} default tables — see BATCH-M-NOTES.md).
 * The Hybrid column is the shipped state: it equals the current {@code
 * pref_shortcut_*_default} resources row for row, so applying Harold Hybrid and
 * removing the keys (what Reset does) land on the same map. The TalkBack Familiar
 * column is the pre-layer-4 base table, captured from the pristine {@code
 * donottranslate.xml}; the four gestures TalkBack does not have are handled per flag
 * M-2 in the batch notes. The VoiceOver Familiar column equals the Hybrid column in
 * 1.0 — flag M-1 in the batch notes enumerates why, delta by delta.
 */
public final class GesturePresetManager {

  /**
   * The number of gesture sets a preset writes. {@code GestureShortcutMapping}'s own
   * constant is private; the set count is 2 per the {@code pref_gesture_set} registry
   * (the same hardcode Batch I's reset uses).
   */
  public static final int NUMBER_OF_GESTURE_SETS = 2;

  // Column indexes into PRESET_TABLE rows (column 0 is the preference key).
  private static final int COLUMN_HYBRID = 1;
  private static final int COLUMN_TALKBACK = 2;
  private static final int COLUMN_VOICEOVER = 3;

  /**
   * One row per gesture key, in {@code TalkBackGesture} enum order: {preference key,
   * Harold Hybrid value, TalkBack Familiar value, VoiceOver Familiar value}. Values are
   * the {@code shortcut_value_*} action-key strings the mapping resolves.
   */
  private static final int[][] PRESET_TABLE = {
    {R.string.pref_shortcut_up_key, R.string.shortcut_value_selected_setting_previous_action, R.string.shortcut_value_selected_setting_previous_action, R.string.shortcut_value_selected_setting_previous_action},
    {R.string.pref_shortcut_down_key, R.string.shortcut_value_selected_setting_next_action, R.string.shortcut_value_selected_setting_next_action, R.string.shortcut_value_selected_setting_next_action},
    {R.string.pref_shortcut_left_key, R.string.shortcut_value_previous, R.string.shortcut_value_previous, R.string.shortcut_value_previous},
    {R.string.pref_shortcut_right_key, R.string.shortcut_value_next, R.string.shortcut_value_next, R.string.shortcut_value_next},
    {R.string.pref_shortcut_up_and_down_key, R.string.shortcut_value_select_previous_setting, R.string.shortcut_value_select_previous_setting, R.string.shortcut_value_select_previous_setting},
    {R.string.pref_shortcut_down_and_up_key, R.string.shortcut_value_select_next_setting, R.string.shortcut_value_select_next_setting, R.string.shortcut_value_select_next_setting},
    {R.string.pref_shortcut_left_and_right_key, R.string.shortcut_value_scroll_back, R.string.shortcut_value_scroll_back, R.string.shortcut_value_scroll_back},
    {R.string.pref_shortcut_right_and_left_key, R.string.shortcut_value_scroll_forward, R.string.shortcut_value_scroll_forward, R.string.shortcut_value_scroll_forward},
    {R.string.pref_shortcut_up_and_left_key, R.string.shortcut_value_home, R.string.shortcut_value_home, R.string.shortcut_value_home},
    {R.string.pref_shortcut_up_and_right_key, R.string.shortcut_value_talkback_breakout, R.string.shortcut_value_talkback_breakout, R.string.shortcut_value_talkback_breakout},
    {R.string.pref_shortcut_down_and_left_key, R.string.shortcut_value_back, R.string.shortcut_value_back, R.string.shortcut_value_back},
    {R.string.pref_shortcut_down_and_right_key, R.string.shortcut_value_talkback_breakout, R.string.shortcut_value_talkback_breakout, R.string.shortcut_value_talkback_breakout},
    {R.string.pref_shortcut_right_and_down_key, R.string.shortcut_value_notifications, R.string.shortcut_value_notifications, R.string.shortcut_value_notifications},
    {R.string.pref_shortcut_right_and_up_key, R.string.shortcut_value_voice_commands, R.string.shortcut_value_voice_commands, R.string.shortcut_value_voice_commands},
    {R.string.pref_shortcut_left_and_down_key, R.string.shortcut_value_screen_search, R.string.shortcut_value_screen_search, R.string.shortcut_value_screen_search},
    {R.string.pref_shortcut_left_and_up_key, R.string.shortcut_value_overview, R.string.shortcut_value_overview, R.string.shortcut_value_overview},
    {R.string.pref_shortcut_1finger_2tap_key, R.string.shortcut_value_action_setting_activate_current_action, R.string.shortcut_value_action_setting_activate_current_action, R.string.shortcut_value_action_setting_activate_current_action},
    {R.string.pref_shortcut_1finger_2tap_hold_key, R.string.shortcut_value_perform_long_click_action, R.string.shortcut_value_perform_long_click_action, R.string.shortcut_value_perform_long_click_action},
    {R.string.pref_shortcut_2finger_1tap_key, R.string.shortcut_value_pause_or_resume_feedback, R.string.shortcut_value_pause_or_resume_feedback, R.string.shortcut_value_pause_or_resume_feedback},
    {R.string.pref_shortcut_2finger_1tap_hold_key, R.string.shortcut_long_press_talkback_exit, R.string.shortcut_long_press_talkback_exit, R.string.shortcut_long_press_talkback_exit},
    {R.string.pref_shortcut_2finger_2tap_key, R.string.shortcut_value_magic_tap, R.string.shortcut_value_media_control_or_voice_input, R.string.shortcut_value_magic_tap},
    {R.string.pref_shortcut_2finger_3tap_key, R.string.shortcut_value_screen_search, R.string.shortcut_value_read_from_current, R.string.shortcut_value_screen_search},
    {R.string.pref_shortcut_2finger_4tap_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned},
    {R.string.pref_shortcut_3finger_1tap_key, R.string.shortcut_value_where_am_i, R.string.shortcut_value_talkback_breakout, R.string.shortcut_value_where_am_i},
    {R.string.pref_shortcut_3finger_2tap_key, R.string.shortcut_value_toggle_speech, R.string.shortcut_value_copy, R.string.shortcut_value_toggle_speech},
    {R.string.pref_shortcut_3finger_3tap_key, R.string.shortcut_value_show_hide_screen, R.string.shortcut_value_paste, R.string.shortcut_value_show_hide_screen},
    {R.string.pref_shortcut_3finger_3tap_hold_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned},
    {R.string.pref_shortcut_3finger_4tap_key, R.string.shortcut_value_copy_last_spoken_phrase, R.string.shortcut_value_unassigned, R.string.shortcut_value_copy_last_spoken_phrase},
    {R.string.pref_shortcut_4finger_1tap_key, R.string.shortcut_value_first_in_screen, R.string.shortcut_value_practice_gestures, R.string.shortcut_value_first_in_screen},
    {R.string.pref_shortcut_4finger_1tap_top_key, R.string.shortcut_value_first_in_screen, R.string.shortcut_value_practice_gestures, R.string.shortcut_value_first_in_screen},
    {R.string.pref_shortcut_4finger_1tap_bottom_key, R.string.shortcut_value_last_in_screen, R.string.shortcut_value_practice_gestures, R.string.shortcut_value_last_in_screen},
    {R.string.pref_shortcut_4finger_2tap_key, R.string.shortcut_value_practice_gestures, R.string.shortcut_value_tutorial, R.string.shortcut_value_practice_gestures},
    {R.string.pref_shortcut_4finger_3tap_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned},
    {R.string.pref_shortcut_2finger_swipe_up_key, R.string.shortcut_value_read_from_top, R.string.shortcut_value_scroll_up, R.string.shortcut_value_read_from_top},
    {R.string.pref_shortcut_2finger_swipe_down_key, R.string.shortcut_value_read_from_current, R.string.shortcut_value_scroll_down, R.string.shortcut_value_read_from_current},
    {R.string.pref_shortcut_2finger_swipe_left_key, R.string.shortcut_value_scroll_left, R.string.shortcut_value_scroll_left, R.string.shortcut_value_scroll_left},
    {R.string.pref_shortcut_2finger_swipe_right_key, R.string.shortcut_value_scroll_right, R.string.shortcut_value_scroll_right, R.string.shortcut_value_scroll_right},
    {R.string.pref_shortcut_3finger_swipe_up_key, R.string.shortcut_value_scroll_forward, R.string.shortcut_value_select_previous_setting, R.string.shortcut_value_scroll_forward},
    {R.string.pref_shortcut_3finger_swipe_down_key, R.string.shortcut_value_scroll_back, R.string.shortcut_value_select_next_setting, R.string.shortcut_value_scroll_back},
    {R.string.pref_shortcut_3finger_swipe_left_key, R.string.shortcut_value_scroll_forward, R.string.shortcut_value_select_previous_setting, R.string.shortcut_value_scroll_forward},
    {R.string.pref_shortcut_3finger_swipe_right_key, R.string.shortcut_value_scroll_back, R.string.shortcut_value_select_next_setting, R.string.shortcut_value_scroll_back},
    {R.string.pref_shortcut_4finger_swipe_up_key, R.string.shortcut_value_previous_window, R.string.shortcut_value_previous_window, R.string.shortcut_value_previous_window},
    {R.string.pref_shortcut_4finger_swipe_down_key, R.string.shortcut_value_next_window, R.string.shortcut_value_next_window, R.string.shortcut_value_next_window},
    {R.string.pref_shortcut_4finger_swipe_left_key, R.string.shortcut_value_prev_container, R.string.shortcut_value_prev_container, R.string.shortcut_value_prev_container},
    {R.string.pref_shortcut_4finger_swipe_right_key, R.string.shortcut_value_next_container, R.string.shortcut_value_next_container, R.string.shortcut_value_next_container},
    {R.string.pref_shortcut_2finger_2tap_hold_key, R.string.shortcut_value_label_focused_item, R.string.shortcut_value_start_selection_mode, R.string.shortcut_value_label_focused_item},
    {R.string.pref_shortcut_3finger_1tap_hold_key, R.string.shortcut_value_talkback_breakout, R.string.shortcut_value_screen_search, R.string.shortcut_value_talkback_breakout},
    {R.string.pref_shortcut_3finger_2tap_hold_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_cut, R.string.shortcut_value_unassigned},
    {R.string.pref_shortcut_4finger_2tap_hold_key, R.string.shortcut_value_pass_through_next_gesture, R.string.shortcut_value_pass_through_next_gesture, R.string.shortcut_value_pass_through_next_gesture},
    {R.string.pref_shortcut_2finger_3tap_hold_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_toggle_voice_feedback, R.string.shortcut_value_unassigned},
    {R.string.pref_shortcut_fingerprint_up_key, R.string.shortcut_value_select_previous_setting, R.string.shortcut_value_select_previous_setting, R.string.shortcut_value_select_previous_setting},
    {R.string.pref_shortcut_fingerprint_down_key, R.string.shortcut_value_select_next_setting, R.string.shortcut_value_select_next_setting, R.string.shortcut_value_select_next_setting},
    {R.string.pref_shortcut_fingerprint_left_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned},
    {R.string.pref_shortcut_fingerprint_right_key, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned, R.string.shortcut_value_unassigned},
  };

  /** The Back-mode value each preset stamps, by column (Hybrid/ VoiceOver: Scrub). */
  private static final int[] BACK_MODE_VALUE_RES_IDS = {
    R.string.pref_harold_back_mode_value_scrub,
    R.string.pref_harold_back_mode_value_angle,
    R.string.pref_harold_back_mode_value_scrub,
  };

  private GesturePresetManager() {}

  /**
   * Applies the named preset in full. An unrecognized or "custom" value records only
   * the preset key itself: Custom is a detected state, not an applicable map.
   */
  public static void applyPreset(Context context, SharedPreferences prefs, String presetValue) {
    int column = columnForPreset(context, presetValue);
    SharedPreferences.Editor editor = prefs.edit();
    if (column >= 0) {
      for (int[] row : PRESET_TABLE) {
        String key = context.getString(row[0]);
        String action = context.getString(row[column]);
        for (int gestureSet = 0; gestureSet < NUMBER_OF_GESTURE_SETS; gestureSet++) {
          editor.putString(
              GestureShortcutMapping.getPrefKeyWithGestureSet(key, gestureSet), action);
        }
      }
      editor.putString(
          context.getString(R.string.pref_harold_back_mode_key),
          context.getString(BACK_MODE_VALUE_RES_IDS[column - COLUMN_HYBRID]));
    }
    editor.putString(context.getString(R.string.pref_harold_gesture_preset_key), presetValue);
    editor.apply();
  }

  /**
   * Detects which preset the current assignments match exactly, comparing the
   * effective value (stored value, or the Hybrid resource default when unwritten) of
   * every table key in both gesture sets, plus the Back-mode preference. Returns the
   * "custom" value when nothing matches exactly.
   *
   * <p>Hybrid and VoiceOver Familiar write identical values in 1.0 (flag M-1), so the
   * two are indistinguishable from the assignments alone: when the shared table
   * matches, the recorded value is kept if it names either of them.
   */
  public static String detectPreset(Context context, SharedPreferences prefs) {
    String hybrid = context.getString(R.string.pref_harold_gesture_preset_value_hybrid);
    String voiceover = context.getString(R.string.pref_harold_gesture_preset_value_voiceover);
    if (matchesPreset(context, prefs, COLUMN_TALKBACK)) {
      return context.getString(R.string.pref_harold_gesture_preset_value_talkback);
    }
    if (matchesPreset(context, prefs, COLUMN_HYBRID)) {
      String recorded =
          prefs.getString(context.getString(R.string.pref_harold_gesture_preset_key), hybrid);
      return TextUtils.equals(recorded, voiceover) ? voiceover : hybrid;
    }
    return context.getString(R.string.pref_harold_gesture_preset_value_custom);
  }

  private static boolean matchesPreset(Context context, SharedPreferences prefs, int column) {
    for (int[] row : PRESET_TABLE) {
      String key = context.getString(row[0]);
      String expected = context.getString(row[column]);
      // The mapping's own fallback for an unwritten key is the resource default,
      // which is the Hybrid value (donottranslate.xml holds the Hybrid defaults).
      String hybridDefault = context.getString(row[COLUMN_HYBRID]);
      for (int gestureSet = 0; gestureSet < NUMBER_OF_GESTURE_SETS; gestureSet++) {
        String effective =
            prefs.getString(
                GestureShortcutMapping.getPrefKeyWithGestureSet(key, gestureSet),
                hybridDefault);
        if (!TextUtils.equals(effective, expected)) {
          return false;
        }
      }
    }
    String backMode =
        prefs.getString(
            context.getString(R.string.pref_harold_back_mode_key),
            context.getString(R.string.pref_harold_back_mode_default));
    return TextUtils.equals(
        backMode, context.getString(BACK_MODE_VALUE_RES_IDS[column - COLUMN_HYBRID]));
  }

  /** Returns the preset's display name (the picker entry text) for a preset value. */
  public static String getPresetName(Context context, String presetValue) {
    return context.getString(nameResId(context, presetValue));
  }

  /** Returns the preset's description (the picker row's summary) for a preset value. */
  public static String getPresetSummary(Context context, String presetValue) {
    return context.getString(summaryResId(context, presetValue));
  }

  @StringRes
  private static int nameResId(Context context, String presetValue) {
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_talkback))) {
      return R.string.title_harold_gesture_preset_talkback;
    }
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_voiceover))) {
      return R.string.title_harold_gesture_preset_voiceover;
    }
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_custom))) {
      return R.string.title_harold_gesture_preset_custom;
    }
    return R.string.title_harold_gesture_preset_hybrid;
  }

  @StringRes
  private static int summaryResId(Context context, String presetValue) {
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_talkback))) {
      return R.string.summary_harold_gesture_preset_talkback;
    }
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_voiceover))) {
      return R.string.summary_harold_gesture_preset_voiceover;
    }
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_custom))) {
      return R.string.summary_harold_gesture_preset_custom;
    }
    return R.string.summary_harold_gesture_preset_hybrid;
  }

  /** Returns the table column for a preset value, or -1 for custom/unrecognized. */
  private static int columnForPreset(Context context, String presetValue) {
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_talkback))) {
      return COLUMN_TALKBACK;
    }
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_voiceover))) {
      return COLUMN_VOICEOVER;
    }
    if (TextUtils.equals(
        presetValue, context.getString(R.string.pref_harold_gesture_preset_value_hybrid))) {
      return COLUMN_HYBRID;
    }
    return -1;
  }
}
