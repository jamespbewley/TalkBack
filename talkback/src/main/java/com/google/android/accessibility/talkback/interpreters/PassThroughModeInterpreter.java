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

package com.google.android.accessibility.talkback.interpreters;

import static com.google.android.accessibility.talkback.Interpretation.ID.Value.DIRECT_TOUCH_SESSION_ACTIVITY;
import static com.google.android.accessibility.talkback.Interpretation.ID.Value.DIRECT_TOUCH_SESSION_AUTO_ENTER;
import static com.google.android.accessibility.talkback.Interpretation.ID.Value.DIRECT_TOUCH_SESSION_EXIT;
import static com.google.android.accessibility.talkback.Interpretation.ID.Value.PASS_THROUGH_INTERACTION_END;
import static com.google.android.accessibility.talkback.Interpretation.ID.Value.PASS_THROUGH_INTERACTION_START;

import android.view.accessibility.AccessibilityEvent;
import com.google.android.accessibility.talkback.ActorState;
import com.google.android.accessibility.talkback.Interpretation;
import com.google.android.accessibility.talkback.Pipeline;
import com.google.android.accessibility.utils.AccessibilityEventListener;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.Performance.EventId;

/** Manages pass-through mode by specific touch explore events. */
 *
 * <p>HAROLD (layer 4, Batch O): this interpreter also carries the Direct Touch session
 * branch. While a session runs, touch interactions feed the session's inactivity watchdog
 * instead of arming/ending the one-shot passthrough, and window-state changes drive the
 * session watcher (exit when the user leaves the session's app; auto-enter when a listed
 * app comes to the foreground). Nothing here suppresses or alters any other event flow:
 * the session's passthrough is touch-only, so Harold keeps interpreting and speaking every
 * other event exactly as before (Direct Touch spec section 11).
 */
public class PassThroughModeInterpreter implements AccessibilityEventListener {
  private Pipeline.InterpretationReceiver pipeline;
  private ActorState actorState;
  // The interaction end event will cause the disabling of pass-through mode only when a
  // pass-through-gesture is happening.
  private boolean isInteractionPassThrough;

  public void setPipeline(Pipeline.InterpretationReceiver pipeline) {
    this.pipeline = pipeline;
  }

  public void setActorState(ActorState actorState) {
    this.actorState = actorState;
  }

  @Override
  public int getEventTypes() {
    return AccessibilityEvent.TYPE_TOUCH_INTERACTION_END
        | AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
        // HAROLD (layer 4, Batch O): the Direct Touch window watcher.
        | AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
  }

  @Override
  public void onAccessibilityEvent(AccessibilityEvent event, EventId eventId) {
    if (!FeatureSupport.supportPassthrough()) {
      return;
    }
    // HAROLD (layer 4, Batch O): window-state changes belong to the Direct Touch
    // watcher, in and out of sessions alike.
    if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      interpretWindowStateChanged(event, eventId);
      return;
    }
    if (actorState.getPassThroughModeState().isDirectTouchSessionActive()) {
      // Inside a Direct Touch session, a touch interaction only feeds the inactivity
      // watchdog, measured from the interaction END (spec section 2.3). Crucially, the
      // END must not fall through to the one-shot switch below: its
      // PASS_THROUGH_INTERACTION_END maps to DISABLE_PASSTHROUGH, which would tear the
      // session's region down mid-session.
      if (event.getEventType() == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END) {
        pipeline.input(eventId, event, new Interpretation.ID(DIRECT_TOUCH_SESSION_ACTIVITY));
      }
      return;
    }
    switch (event.getEventType()) {
      case AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
        if (isInteractionPassThrough) {
          pipeline.input(eventId, event, new Interpretation.ID(PASS_THROUGH_INTERACTION_END));
        }
      }
      case AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
        if (actorState.getPassThroughModeState().isPassThroughModeActive()) {
          pipeline.input(eventId, event, new Interpretation.ID(PASS_THROUGH_INTERACTION_START));
          isInteractionPassThrough = true;
        } else {
          isInteractionPassThrough = false;
        }
      }
      default -> {}
    }
  }

  /**
   * HAROLD (layer 4, Batch O): the Direct Touch window watcher. A window-state change to
   * a different package than the session's app is an exit candidate — the actor makes the
   * final call (it re-reads the foreground package and the exit-on-leave preference). A
   * window-state change with no session running is an auto-enter candidate — the actor
   * enters only when the new foreground app is in the Direct Touch Apps list. Events with
   * no package are ignored: a session never ends on a guess.
   */
  private void interpretWindowStateChanged(AccessibilityEvent event, EventId eventId) {
    CharSequence packageName = event.getPackageName();
    if (packageName == null) {
      return;
    }
    if (actorState.getPassThroughModeState().isDirectTouchSessionActive()) {
      String sessionPackage =
          actorState.getPassThroughModeState().getDirectTouchSessionPackage();
      if (!packageName.toString().equals(sessionPackage)) {
        pipeline.input(eventId, event, new Interpretation.ID(DIRECT_TOUCH_SESSION_EXIT));
      }
    } else {
      pipeline.input(eventId, event, new Interpretation.ID(DIRECT_TOUCH_SESSION_AUTO_ENTER));
    }
  }
}
