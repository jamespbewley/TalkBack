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

package com.google.android.accessibility.talkback.monitor;

import static androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED;
import static com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import com.google.android.accessibility.talkback.Feedback;
import com.google.android.accessibility.talkback.Pipeline.FeedbackReturner;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.TalkBackService;
import com.google.android.accessibility.utils.output.FeedbackItem;
import com.google.android.accessibility.utils.output.SpeechController;
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions;
import com.google.android.libraries.accessibility.utils.log.LogUtils;

/**
 * HAROLD: announces "Screen locked" when the keyguard actually engages (James, 2026-12-02).
 *
 * <p>The base announces "Screen off", but screen-off is not lock: with a lock delay, the
 * keyguard engages later, silently. On API 33+ this monitor uses {@link
 * KeyguardManager.KeyguardLockedStateListener} for exact lock transitions; on older versions
 * it falls back to checking the keyguard state when the screen turns off.
 *
 * <p>Unlock is deliberately NOT spoken here: the base's {@code ACTION_USER_PRESENT} path in
 * {@link RingerModeAndScreenMonitor} already fires on the real locked-to-unlocked transition,
 * and its string now reads "Screen unlocked." Speaking here too would double the announcement.
 *
 * <p>Also speaks Harold's fingerprint sensor location guidance right after "Screen locked"
 * (every lock screen appearance, per James, with a settings off switch) on devices with a
 * known in-screen sensor — see {@link FingerprintSensorGuide}.
 *
 * <p>Stability rule: every callback is wrapped so a failure logs and skips; this monitor can
 * never block the accessibility event pipeline.
 */
public class KeyguardLockMonitor {
  private static final String TAG = "KeyguardLockMonitor";

  private final TalkBackService service;
  private final FeedbackReturner pipeline;
  private final KeyguardManager keyguardManager;

  private boolean started = false;
  // The lock state as last observed, so only transitions speak. Seeded silently at start:
  // at cold boot the device *starts* locked (a state, not a transition), and "Screen locked"
  // must not race "Harold starting".
  private boolean lastKnownLocked = false;

  @Nullable private KeyguardManager.KeyguardLockedStateListener lockedStateListener;
  @Nullable private BroadcastReceiver fallbackReceiver;

  public KeyguardLockMonitor(TalkBackService service, FeedbackReturner pipeline) {
    this.service = service;
    this.pipeline = pipeline;
    this.keyguardManager = (KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
  }

  public void startMonitoring() {
    if (started || keyguardManager == null) {
      return;
    }
    started = true;
    try {
      lastKnownLocked = keyguardManager.isKeyguardLocked();
      if (Build.VERSION.SDK_INT >= 33) {
        lockedStateListener = this::onLockedStateChanged;
        keyguardManager.addKeyguardLockedStateListener(
            ContextCompat.getMainExecutor(service), lockedStateListener);
      } else {
        // Pre-33 fallback: check the keyguard at screen-off (lock engagement with no delay is
        // simultaneous; with a delay this misses the later engagement — the known limit of
        // the fallback, accepted in the layer-2 plan).
        fallbackReceiver =
            new BroadcastReceiver() {
              @Override
              public void onReceive(Context context, Intent intent) {
                if (intent == null) {
                  return;
                }
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                  if (keyguardManager.isKeyguardLocked()) {
                    onLockedStateChanged(true);
                  }
                } else if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                  lastKnownLocked = false;
                }
              }
            };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        ContextCompat.registerReceiver(service, fallbackReceiver, filter, RECEIVER_NOT_EXPORTED);
      }
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to start the keyguard lock monitor: %s", e);
    }
  }

  public void stopMonitoring() {
    if (!started) {
      return;
    }
    started = false;
    try {
      if (lockedStateListener != null && keyguardManager != null) {
        keyguardManager.removeKeyguardLockedStateListener(lockedStateListener);
        lockedStateListener = null;
      }
      if (fallbackReceiver != null) {
        service.unregisterReceiver(fallbackReceiver);
        fallbackReceiver = null;
      }
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to stop the keyguard lock monitor: %s", e);
    }
  }

  private void onLockedStateChanged(boolean locked) {
    try {
      if (locked == lastKnownLocked) {
        return;
      }
      lastKnownLocked = locked;
      if (!locked) {
        // Unlock speech is owned by the ACTION_USER_PRESENT path ("Screen unlocked.").
        return;
      }
      SpeakOptions speakOptions =
          SpeakOptions.create()
              .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
              .setFlags(FeedbackItem.FLAG_NO_HISTORY);
      pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.speech(service.getString(R.string.value_harold_screen_locked), speakOptions));
      announceFingerprintGuidance();
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the lock state change: %s", e);
    }
  }

  /**
   * HAROLD: after "Screen locked", tells the user where the in-screen fingerprint sensor is
   * (James: every lock screen appearance; settings off switch; known device families only).
   */
  private void announceFingerprintGuidance() {
    try {
      if (!FingerprintSensorGuide.isEnabled(service)) {
        return;
      }
      int descriptionResId = FingerprintSensorGuide.descriptionResId(service);
      if (descriptionResId == 0) {
        return;
      }
      SpeakOptions speakOptions =
          SpeakOptions.create()
              .setQueueMode(SpeechController.QUEUE_MODE_QUEUE)
              .setFlags(FeedbackItem.FLAG_NO_HISTORY);
      pipeline.returnFeedback(
          EVENT_ID_UNTRACKED, Feedback.speech(service.getString(descriptionResId), speakOptions));
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the fingerprint sensor location: %s", e);
    }
  }
}
