/*
 * Copyright (C) 2020 Google Inc.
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

package com.google.android.accessibility.talkback.actor;

import static com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Region;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import com.google.android.accessibility.talkback.Feedback;
import com.google.android.accessibility.talkback.Pipeline;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.output.SpeechController;
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import java.util.Timer;
import java.util.TimerTask;

/**
 * This class support the enable/disable Touch Explore Pass Through mode. Once the system enters the
 * pass-through mode {@link #setTouchExplorePassThrough(boolean)}, a background timer is set {@link
 * #startPassThroughGuardTimer()}. If no user touch activity before the timer expires, system
 * automatically exits the pass-through mode. On the other hand, when touch activity detected, it
 * needs to abort the timer {@link #cancelPassThroughGuardTimer()} to prevent the early exit from
 * the pass-through mode as well as the Earcon.
 */
public class PassThroughModeActor {
  private static final String TAG = "PassThroughModeActor";

  // The maximum time of Pass-Through mode held from pass-through gesture detected till the next
  // touch interaction start event.
  private static final long PASS_THROUGH_IDLE_MS = 4000; // 4 seconds
  private boolean touchExplorePassThroughActive;
  private Pipeline.FeedbackReturner pipeline;
  private Timer passThroughGuardTimer;
  private AccessibilityService service;
  private boolean locked;
  private PassThroughModeDialog passThroughDialog;

  ////////////////////////////////////////////////////////////////////////////////////////////////
  // HAROLD (layer 4, Batch O): Direct Touch sessions.
  //
  // A Direct Touch session is a persistent full-screen passthrough held through the same
  // lock mechanism the Braille IME uses, owned and announced by this actor. The session
  // changes nothing about how events are interpreted or spoken: passthrough is touch-only,
  // so every event-driven announcement (notifications, window and content changes, the
  // app's own announcements) keeps flowing exactly as it does without a session (spec
  // section 11, James's stipulation — ship gate D11). The only thing the session removes
  // is Harold's interception of the touches themselves.
  //
  // The framework exposes one passthrough region per display per service, so the lock
  // has exactly one owner at a time; lockOwner tracks whose it is.

  /** No one holds the passthrough lock. */
  private static final int LOCK_OWNER_NONE = 0;

  /** The Braille IME holds the lock (Braille Screen Input is up). */
  private static final int LOCK_OWNER_BRAILLE_IME = 1;

  /** A Direct Touch session holds the lock. */
  private static final int LOCK_OWNER_DIRECT_TOUCH = 2;

  private int lockOwner = LOCK_OWNER_NONE;
  private boolean directTouchSessionActive;
  private boolean directTouchSessionAuto;
  private String directTouchSessionPackage;
  private Timer directTouchWatchdogTimer;
  private DirectTouchDialog directTouchDialog;

  ////////////////////////////////////////////////////////////////////////////////////////////////
  // Inner class for actor-state reader

  /** Read-only interface for actor-state data. */
  public class State {
    public boolean isPassThroughModeActive() {
      return PassThroughModeActor.this.touchExplorePassThroughActive;
    }

    /** HAROLD: whether a Direct Touch session is running. */
    public boolean isDirectTouchSessionActive() {
      return PassThroughModeActor.this.directTouchSessionActive;
    }

    /** HAROLD: the package the running Direct Touch session belongs to, or null. */
    public String getDirectTouchSessionPackage() {
      return PassThroughModeActor.this.directTouchSessionPackage;
    }
  }

  public final PassThroughModeActor.State state = new PassThroughModeActor.State();

  public PassThroughModeActor(AccessibilityService service) {
    this.service = service;
    passThroughDialog = new PassThroughModeDialog(service);
    directTouchDialog = new DirectTouchDialog(service);
  }

  public void onDestroy() {
    cancelPassThroughGuardTimer();
    cancelDirectTouchWatchdog();
  }

  public void setPipeline(Pipeline.FeedbackReturner pipeline) {
    this.pipeline = pipeline;
    passThroughDialog.setPipeline(pipeline);
    directTouchDialog.setPipeline(pipeline);
  }

  /**
   * Enables/disables the touch-explore pass-through.
   *
   * <p>This is a no-op if sdk version is below R.
   *
   * @param enable {@code true} if the touch-explore pass-through should be enabled, {@code false}
   *     otherwise.
   */
  public void setTouchExplorePassThrough(boolean enable) {
    if (FeatureSupport.supportPassthrough() && !locked) {
      if (enable) {
        service.setTouchExplorationPassthroughRegion(
            Display.DEFAULT_DISPLAY, getRegionOfFullScreen(service));
        startPassThroughGuardTimer();
        LogUtils.v(TAG, "Enter touch explore pass-through mode.");
        pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.sound(R.raw.chime_up));
      } else {
        service.setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, new Region());
        if (touchExplorePassThroughActive) {
          LogUtils.v(TAG, "Leave touch explore pass-through mode.");
          pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.sound(R.raw.chime_down));
        }
      }
      touchExplorePassThroughActive = enable;
    }
  }

  public void showEducationDialog() {
    // The pass-through shortcut can be assigned to any gestures(including 1-finger).
    if (FeatureSupport.supportPassthrough() && !locked) {
      if (passThroughDialog.getShouldShowDialogPref()) {
        LogUtils.v(TAG, "Enter touch explore pass-through confirm dialog.");
        passThroughDialog.showDialog();
      } else {
        setTouchExplorePassThrough(/* enable= */ true);
      }
    }
  }

  /** Force enter the pass-through lock mode without the interrupt from touch-interaction. */
  public void lockTouchExplorePassThrough(Region region) {
    if (FeatureSupport.supportPassthrough()) {
      if (region != null && !region.isEmpty()) {
        // HAROLD (layer 4, Batch O): the Braille IME is taking the lock. If a Direct
        // Touch session holds it, the session ends first (spec section 7: the IME
        // appearing mid-session ends the session — typing needs Harold, and the two
        // must never fight over the one region). Device check D6 confirms on device.
        if (lockOwner == LOCK_OWNER_DIRECT_TOUCH) {
          exitDirectTouchSession();
        }
        cancelPassThroughGuardTimer();
        locked = true;
        lockOwner = LOCK_OWNER_BRAILLE_IME;
        touchExplorePassThroughActive = true;
        service.setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, region);
        LogUtils.v(TAG, "Enter touch explore pass-through lock mode.");
      } else {
        // HAROLD (layer 4, Batch O): a null-region unlock from the Braille IME must not
        // tear down a Direct Touch session; the IME only unlocks what it locked.
        if (lockOwner == LOCK_OWNER_DIRECT_TOUCH) {
          LogUtils.v(TAG, "Ignoring a Braille IME unlock during a Direct Touch session.");
          return;
        }
        service.setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, new Region());
        locked = false;
        lockOwner = LOCK_OWNER_NONE;
        if (touchExplorePassThroughActive) {
          touchExplorePassThroughActive = false;
          LogUtils.v(TAG, "Leave touch explore pass-through lock mode.");
        }
      }
    }
  }

  ////////////////////////////////////////////////////////////////////////////////////////////////
  // HAROLD (layer 4, Batch O): Direct Touch session control.

  /**
   * Toggles a Direct Touch session (the rotor step, the Harold menu, and the keyboard
   * combo all land here). The first manual entry shows the education dialog instead of
   * entering; the dialog's confirmation re-enters through {@link
   * #enterDirectTouchSession(boolean)} (spec section 5.3).
   */
  public void toggleDirectTouchSession() {
    if (!FeatureSupport.supportPassthrough()) {
      return;
    }
    if (directTouchSessionActive) {
      exitDirectTouchSession();
      return;
    }
    if (lockOwner == LOCK_OWNER_BRAILLE_IME) {
      // Spec section 7: a session is never entered while Braille Screen Input holds
      // the lock. The toggle simply does not take; device check D6 covers the case.
      LogUtils.v(TAG, "Direct Touch entry refused: Braille Screen Input holds the lock.");
      return;
    }
    if (directTouchDialog.getShouldShowDialogPref()) {
      directTouchDialog.showDialog();
      return;
    }
    enterDirectTouchSession(/* auto= */ false);
  }

  /**
   * Enters a Direct Touch session: the full screen is locked into passthrough, and the
   * entry is announced. Nothing else about the service changes — in particular no
   * interpreter, mapper, or speech path is touched, so Harold keeps reading the screen
   * (spec section 11). {@code auto} sessions come from the Direct Touch Apps list.
   */
  public void enterDirectTouchSession(boolean auto) {
    if (!FeatureSupport.supportPassthrough() || directTouchSessionActive) {
      return;
    }
    if (lockOwner == LOCK_OWNER_BRAILLE_IME) {
      LogUtils.v(TAG, "Direct Touch entry refused: Braille Screen Input holds the lock.");
      return;
    }
    if (auto && !isCurrentAppDirectTouchListed()) {
      // The window watcher asks on every foreground change; only listed apps engage.
      return;
    }
    cancelPassThroughGuardTimer();
    locked = true;
    lockOwner = LOCK_OWNER_DIRECT_TOUCH;
    touchExplorePassThroughActive = true;
    directTouchSessionActive = true;
    directTouchSessionAuto = auto;
    directTouchSessionPackage = getCurrentPackageName();
    service.setTouchExplorationPassthroughRegion(
        Display.DEFAULT_DISPLAY, getRegionOfFullScreen(service));
    LogUtils.v(TAG, "Enter Direct Touch session (auto=%s).", auto);
    announceDirectTouchState(/* on= */ true);
    restartDirectTouchWatchdog();
  }

  /** Ends the running Direct Touch session, if any, and announces the exit. */
  public void exitDirectTouchSession() {
    if (!directTouchSessionActive) {
      return;
    }
    cancelDirectTouchWatchdog();
    service.setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, new Region());
    locked = false;
    lockOwner = LOCK_OWNER_NONE;
    touchExplorePassThroughActive = false;
    directTouchSessionActive = false;
    directTouchSessionAuto = false;
    directTouchSessionPackage = null;
    LogUtils.v(TAG, "Leave Direct Touch session.");
    announceDirectTouchState(/* on= */ false);
  }

  /**
   * The window watcher's exit path: ends the session when the user has really left the
   * session's app. Honors the Exit-when-leaving preference (spec section 5.2, default
   * on); when it is off, manual sessions survive app switches and only an explicit exit
   * ends them. The foreground package is re-read here, at feedback time, so a window
   * event that did not actually change the foreground app (an in-app dialog, a pane)
   * never ends a session.
   */
  public void exitDirectTouchSessionIfLeavingApp() {
    if (!directTouchSessionActive) {
      return;
    }
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
    boolean exitOnLeave =
        prefs.getBoolean(
            service.getString(R.string.pref_harold_direct_touch_exit_on_leave_key), true);
    if (!exitOnLeave) {
      return;
    }
    String currentPackage = getCurrentPackageName();
    if (currentPackage != null && currentPackage.equals(directTouchSessionPackage)) {
      return;
    }
    exitDirectTouchSession();
  }

  /** Feeds the inactivity watchdog: a touch interaction ended inside the session. */
  public void onDirectTouchActivity() {
    if (directTouchSessionActive) {
      restartDirectTouchWatchdog();
    }
  }

  /** Whether the foreground app is in the user's Direct Touch Apps list. */
  private boolean isCurrentAppDirectTouchListed() {
    String currentPackage = getCurrentPackageName();
    if (currentPackage == null) {
      return false;
    }
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
    java.util.Set<String> listedApps =
        prefs.getStringSet(service.getString(R.string.pref_harold_direct_touch_apps_key), null);
    return listedApps != null && listedApps.contains(currentPackage);
  }

  /** The package of the active window's root node, or null when it cannot be read. */
  private String getCurrentPackageName() {
    AccessibilityNodeInfo root = service.getRootInActiveWindow();
    if (root == null) {
      return null;
    }
    CharSequence packageName = root.getPackageName();
    root.recycle();
    return packageName == null ? null : packageName.toString();
  }

  /** Speaks "Direct Touch on"/"Direct Touch off" and plays the passthrough chime. */
  private void announceDirectTouchState(boolean on) {
    if (pipeline == null) {
      return;
    }
    // One Part carrying both the speech and the chime, returned through the same
    // (EventId, Part.Builder) overload the base actor already uses for its chimes.
    pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.Part.builder()
            .speech(
                service.getString(
                    on
                        ? R.string.value_harold_direct_touch_on
                        : R.string.value_harold_direct_touch_off),
                SpeakOptions.create().setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT))
            .sound(on ? R.raw.chime_up : R.raw.chime_down));
  }

  /** (Re)starts the inactivity watchdog from the timeout preference (spec section 5.2). */
  private void restartDirectTouchWatchdog() {
    cancelDirectTouchWatchdog();
    if (!directTouchSessionActive) {
      return;
    }
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
    String timeout =
        prefs.getString(service.getString(R.string.pref_harold_direct_touch_timeout_key), "never");
    long timeoutMs;
    try {
      timeoutMs = Long.parseLong(timeout) * 60_000L;
    } catch (NumberFormatException e) {
      // "never" (and anything unreadable) means no watchdog.
      return;
    }
    if (timeoutMs <= 0) {
      return;
    }
    directTouchWatchdogTimer = new Timer();
    directTouchWatchdogTimer.schedule(new DirectTouchTimeoutTask(), timeoutMs);
  }

  private void cancelDirectTouchWatchdog() {
    if (directTouchWatchdogTimer != null) {
      directTouchWatchdogTimer.cancel();
      directTouchWatchdogTimer = null;
    }
  }

  private class DirectTouchTimeoutTask extends TimerTask {
    @Override
    public void run() {
      // Modeled on PassThroughExitTask: the timeout ends the session, with the normal
      // exit announcement, exactly as an explicit exit would.
      exitDirectTouchSession();
    }
  }

  /**
   * The 4-second guard time is used when no touch activity after system enters pass-through mode.
   * Timer expires triggering the exit of pass-through mode. On the other hand, when any touch
   * activity detected, the timer should be killed.
   */
  public void cancelPassThroughGuardTimer() {
    if (touchExplorePassThroughActive && !locked) {
      passThroughGuardTimer.cancel();
    }
  }

  private void startPassThroughGuardTimer() {
    passThroughGuardTimer = new Timer();
    passThroughGuardTimer.schedule(new PassThroughExitTask(), PASS_THROUGH_IDLE_MS);
  }

  private class PassThroughExitTask extends TimerTask {
    @Override
    public void run() {
      // While in locked mode, we can ignore the time out event
      if (!locked) {
        setTouchExplorePassThrough(false);
      }
    }
  }

  private Region getRegionOfFullScreen(Context context) {
    final DisplayMetrics metrics = new DisplayMetrics();
    final Display display;
    DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
    display = dm.getDisplay(Display.DEFAULT_DISPLAY);
    if (display == null) {
      return new Region();
    } else {
      display.getRealMetrics(metrics);
      return new Region(0, 0, metrics.widthPixels, metrics.heightPixels);
    }
  }
}
