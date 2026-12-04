/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.google.android.accessibility.talkback.compositor;

import android.content.Context;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.monitor.BatteryMonitor;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * HAROLD (D-30): Harold's own label for the status-bar battery item — "Battery level 87%."
 * / "Battery power 87%." (Decision 23 phrasing) — in place of SystemUI's own format
 * ("Battery 87%"), so the status bar agrees with Harold's start and charger lines.
 *
 * <p>{@link #tryLabel} returns a label only when ALL of these hold, and null on any miss
 * or any error (fail-open: the node then speaks exactly what it speaks without this
 * class):
 *
 * <ol>
 *   <li>the node's package is {@code com.android.systemui} (checked first — every other
 *       node pays one string comparison and nothing else);
 *   <li>the node's view-id text exactly equals a candidate battery id (exact equality,
 *       never {@code contains}, so similarly named ids cannot false-positive);
 *   <li>a battery level is known — the level published by {@link BatteryMonitor} — so a
 *       number is never invented; the percentage and phrasing both come from the monitor,
 *       the same source as every other battery line.
 * </ol>
 *
 * <p>The candidate id is AOSP SystemUI knowledge, labeled as such: SystemUI is not in
 * this repo, so the id is not provable from Harold's code. It is the status-bar battery
 * icon ({@code BatteryMeterView}, declared {@code @+id/battery} in the status bar
 * layout). One UI's id is unknown; the id set is a small constant list, extendable per
 * OEM as evidence arrives, and a rename degrades silently to today's pass-through —
 * never to wrong speech.
 */
public final class HaroldBatteryNodeLabel {

  private static final String SYSTEM_UI_PACKAGE_NAME = "com.android.systemui";

  // AOSP SystemUI's status-bar battery view id (external knowledge, see above).
  private static final String BATTERY_VIEW_ID_TEXT = "com.android.systemui:id/battery";

  private HaroldBatteryNodeLabel() {}

  /**
   * Returns Harold's battery sentence for {@code node} if it is the status-bar battery
   * item and a level is known; otherwise null, and the caller uses the node's own text.
   */
  public static @Nullable CharSequence tryLabel(
      AccessibilityNodeInfoCompat node, Context context) {
    try {
      if (node == null || context == null) {
        return null;
      }
      CharSequence packageName = node.getPackageName();
      if (packageName == null || !SYSTEM_UI_PACKAGE_NAME.contentEquals(packageName)) {
        return null;
      }
      if (!BATTERY_VIEW_ID_TEXT.equals(AccessibilityNodeInfoUtils.getViewIdText(node))) {
        return null;
      }
      int level = BatteryMonitor.getLastKnownLevel();
      if (level == BatteryMonitor.UNKNOWN_LEVEL) {
        return null;
      }
      return BatteryMonitor.batterySentence(context, level);
    } catch (RuntimeException e) {
      // Fail open: any failure leaves the node's own text in place.
      return null;
    }
  }
}
