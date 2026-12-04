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
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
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
 * HAROLD: announces "Screen locked" when the keyguard actually engages and "Screen unlocked"
 * on the real locked-to-unlocked transition (James, 2026-12-02).
 *
 * <p>Why this does not use {@code KeyguardManager.KeyguardLockedStateListener}: registering
 * that listener requires {@code android.permission.SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE}, whose
 * protection level is {@code signature|module|role}. An app signed with a user's own key can
 * never hold it, so registration throws {@code SecurityException} on every install like
 * Harold's. The first version of this monitor made exactly that call inside a try/catch, the
 * catch swallowed the exception, and the monitor was silently dead on device — neither
 * announcement ever fired. (Verified against the API reference and the AOSP framework
 * manifest, 2026-12-03.)
 *
 * <p>Mechanism instead — plain broadcasts any app may receive: on {@code ACTION_SCREEN_OFF},
 * poll {@link KeyguardManager#isKeyguardLocked()} on a short schedule (first check after a
 * brief settle delay, then every couple of seconds for a bounded window) and speak the first
 * time the keyguard is observed engaged. The settle delay also guarantees the speech is
 * enqueued after {@code RingerModeAndScreenMonitor}'s screen-off handling has run its {@code
 * clearQueues()}, which would otherwise wipe it. On {@code ACTION_USER_PRESENT} — the real
 * locked-to-unlocked transition — speak "Screen unlocked." if a lock engagement was observed
 * (or seeded) beforehand. The base's own copy of the unlock announcement in {@code
 * RingerModeAndScreenMonitor} is suppressed via {@code setSuppressDeviceUnlockedSpeech} so
 * the line is never spoken twice.
 *
 * <p>Known limit, accepted: a keyguard that engages later than the check window after
 * screen-off (a very long lock delay) is missed, as is a lock-unlock cycle that completes
 * inside the first settle delay (no lock screen was ever really presented). The base's
 * "Screen off." line is untouched: screen-off and lock are different events, and both are
 * announced, in that order.
 *
 * <p>Also speaks Harold's fingerprint sensor location guidance when the lock screen is
 * ACTIVE — on every wake that lands on the keyguard (James's D-33 ruling: the guidance
 * belongs to the moment the user is about to reach for the sensor, not to the moment the
 * screen locks) — with a settings off switch, on devices with a known in-screen sensor —
 * see {@link FingerprintSensorGuide}.
 *
 * <p>Stability rule: every callback is wrapped so a failure logs and skips; this monitor can
 * never block the accessibility event pipeline.
 */
public class KeyguardLockMonitor {
  private static final String TAG = "KeyguardLockMonitor";

  // Delay before the first isKeyguardLocked() check after screen-off: long enough for the
  // keyguard to engage on an immediate lock and for the base's screen-off queue clear to
  // have run; short enough that "Screen locked" still lands as part of the lock moment.
  private static final long FIRST_CHECK_DELAY_MS = 600;
  // Re-check cadence while the screen stays off and no engagement has been observed yet
  // (covers the system's "lock after screen off" delay settings).
  private static final long RECHECK_INTERVAL_MS = 2000;
  // Total window after screen-off during which engagement is watched for.
  private static final long CHECK_WINDOW_MS = 30000;

  private final TalkBackService service;
  private final FeedbackReturner pipeline;
  private final KeyguardManager keyguardManager;
  private final Handler handler = new Handler(Looper.getMainLooper());

  private boolean started = false;
  // The lock state as last observed, so only transitions speak. Seeded silently at start:
  // at cold boot the device *starts* locked (a state, not a transition), and "Screen locked"
  // must not race "Harold starting". The seed does count as a known locked state for the
  // unlock side: the first real unlock after boot is a real transition and is announced.
  private boolean lastKnownLocked = false;

  @Nullable private BroadcastReceiver receiver;
  private boolean checkingForLock = false;
  private long screenOffTimeMs = 0;

  private final Runnable lockCheckRunnable =
      new Runnable() {
        @Override
        public void run() {
          checkForLockEngagement();
        }
      };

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
      // HAROLD (D-33): if the service (re)starts while the device is already sitting at an
      // active lock screen, no ACTION_SCREEN_ON will arrive until the next sleep/wake
      // cycle — fire the fingerprint guidance once now, through the same gates.
      PowerManager powerManager =
          (PowerManager) service.getSystemService(Context.POWER_SERVICE);
      if (powerManager != null && powerManager.isInteractive() && lastKnownLocked) {
        announceFingerprintGuidance();
      }
      receiver =
          new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
              if (intent == null || intent.getAction() == null) {
                return;
              }
              switch (intent.getAction()) {
                case Intent.ACTION_SCREEN_OFF -> onScreenOff();
                case Intent.ACTION_SCREEN_ON -> onScreenOn();
                case Intent.ACTION_USER_PRESENT -> onUserPresent();
                default -> {}
              }
            }
          };
      IntentFilter filter = new IntentFilter();
      filter.addAction(Intent.ACTION_SCREEN_OFF);
      filter.addAction(Intent.ACTION_SCREEN_ON);
      filter.addAction(Intent.ACTION_USER_PRESENT);
      ContextCompat.registerReceiver(service, receiver, filter, RECEIVER_NOT_EXPORTED);
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to start the keyguard lock monitor: %s", e);
    }
  }

  public void stopMonitoring() {
    if (!started) {
      return;
    }
    started = false;
    cancelLockChecks();
    try {
      if (receiver != null) {
        service.unregisterReceiver(receiver);
        receiver = null;
      }
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to stop the keyguard lock monitor: %s", e);
    }
  }

  private void onScreenOff() {
    try {
      if (lastKnownLocked) {
        return;
      }
      checkingForLock = true;
      screenOffTimeMs = SystemClock.uptimeMillis();
      handler.removeCallbacks(lockCheckRunnable);
      handler.postDelayed(lockCheckRunnable, FIRST_CHECK_DELAY_MS);
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to schedule the lock check: %s", e);
    }
  }

  /**
   * HAROLD (D-33): the screen has come on. If the keyguard is showing, the lock screen is
   * active — the moment the fingerprint guidance belongs to (James's ruling). There is no
   * once-per-lock-session latch: every wake to the lock screen speaks it again, because
   * every wake is a fresh occasion on which the user is about to hunt for the sensor by
   * touch. If the keyguard is not locked (Smart Lock, already unlocked), no lock screen
   * is active and this stays silent.
   */
  private void onScreenOn() {
    try {
      // The screen is on, so the screen-off engagement poll's purpose is spent (this was
      // previously the screen-on case's only behavior, and it is unchanged).
      cancelLockChecks();
      if (keyguardManager == null || !keyguardManager.isKeyguardLocked()) {
        return;
      }
      // Silently seed the lock state: this also repairs engagements the screen-off poll
      // missed (late-engaging keyguard, expired poll window), so the matching "Screen
      // unlocked." still fires on the unlock side.
      lastKnownLocked = true;
      announceFingerprintGuidance();
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to handle the screen-on event: %s", e);
    }
  }

  private void checkForLockEngagement() {
    try {
      if (!checkingForLock || keyguardManager == null) {
        return;
      }
      if (keyguardManager.isKeyguardLocked()) {
        checkingForLock = false;
        onLockEngaged();
        return;
      }
      if (SystemClock.uptimeMillis() - screenOffTimeMs < CHECK_WINDOW_MS) {
        handler.postDelayed(lockCheckRunnable, RECHECK_INTERVAL_MS);
      } else {
        checkingForLock = false;
      }
    } catch (Exception e) {
      checkingForLock = false;
      LogUtils.w(TAG, "Unable to check the keyguard state: %s", e);
    }
  }

  private void cancelLockChecks() {
    checkingForLock = false;
    handler.removeCallbacks(lockCheckRunnable);
  }

  private void onLockEngaged() {
    try {
      if (lastKnownLocked) {
        return;
      }
      lastKnownLocked = true;
      SpeakOptions speakOptions =
          SpeakOptions.create()
              .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
              .setFlags(FeedbackItem.FLAG_NO_HISTORY);
      pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.speech(service.getString(R.string.value_harold_screen_locked), speakOptions));
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the lock: %s", e);
    }
  }

  private void onUserPresent() {
    try {
      cancelLockChecks();
      if (!lastKnownLocked) {
        // No lock engagement was observed (e.g. Smart Lock kept the device unlocked, or a
        // swipe-only keyguard): not a locked-to-unlocked transition, so stay silent —
        // James's rule is that "Screen unlocked" belongs to the real transition only.
        return;
      }
      lastKnownLocked = false;
      // Same speech options the base used for this line, so it behaves identically in the
      // speech queue; the base's own copy is suppressed (see TalkBackService).
      SpeakOptions speakOptions =
          SpeakOptions.create()
              .setQueueMode(
                  SpeechController.QUEUE_MODE_INTERRUPT_AND_UNINTERRUPTIBLE_BY_NEW_SPEECH)
              .setFlags(FeedbackItem.FLAG_SKIP_DUPLICATE);
      pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.speech(service.getString(R.string.value_device_unlocked), speakOptions));
    } catch (Exception e) {
      LogUtils.w(TAG, "Unable to announce the unlock: %s", e);
    }
  }

  /**
   * HAROLD: tells the user where the in-screen fingerprint sensor is, when the lock screen
   * is active (James, D-33: on lock screen appearance — every wake to the keyguard — not at
   * the lock moment; settings off switch; known device families only). Queued, never
   * interrupting: at wake, the lock screen's own feedback goes first and this follows.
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
