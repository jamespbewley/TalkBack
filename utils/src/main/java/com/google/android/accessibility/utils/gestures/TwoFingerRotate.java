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

package com.google.android.accessibility.utils.gestures;

import static android.util.Log.VERBOSE;
import static android.view.MotionEvent.INVALID_POINTER_ID;

import android.content.Context;
import android.graphics.PointF;
import android.os.Build;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import androidx.annotation.IntDef;
import androidx.annotation.RequiresApi;
import com.google.android.accessibility.utils.Performance.EventId;
import com.google.android.accessibility.utils.R;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * HAROLD (layer 4, Batch F): matches a two-finger rotation — both fingers down, twisting
 * around their shared centroid. This is the VoiceOver rotor gesture; one instance matches
 * one direction, and the manifold builds a forward and a backward instance.
 *
 * <p>The matcher accumulates the signed angle of the axis between the two pointers. When
 * the accumulated angle reaches {@link #ROTATION_THRESHOLD_DEGREES} in the instance's
 * direction, the gesture completes. Completion is mid-stream (the fingers are still
 * down): the manifold cancels every other matcher and the touch monitor clears this one,
 * so a continuing rotation re-anchors on the next move event and can step again — the
 * rotor behaves like a knob, one step per threshold of twist, without lifting the
 * fingers.
 *
 * <p>Fail-open discipline (plan risk R2 — false positives are the enemy): anything that
 * is not clearly a rotation cancels this matcher and leaves the stream to the other
 * matchers — a third finger, a finger lifting before the threshold, a long translation
 * of both fingers (a two-finger swipe), or a pinch/spread. Cancelling never consumes the
 * stream; the swipe and tap matchers are unaffected. The matcher also does not CLAIM
 * the stream (startGesture) until the rotation is discriminated (D-32): an early claim
 * would latch the touch monitor's gesture-started flag and suppress delegation of
 * plain two-finger swipes — on the lock screen, that delegation is the unlock.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
public class TwoFingerRotate extends GestureMatcher {

  @Retention(RetentionPolicy.SOURCE)
  @IntDef({DIRECTION_FORWARD, DIRECTION_BACKWARD})
  @interface Direction {}

  /** Clockwise as seen on screen (screen coordinates: y grows downward). */
  public static final int DIRECTION_FORWARD = 1;

  /** Counterclockwise as seen on screen. */
  public static final int DIRECTION_BACKWARD = -1;

  // Tuning constants, named for adjustment at the device gates (plan, Batch F).
  // The accumulated twist, in degrees, that completes one rotor step.
  private static final double ROTATION_THRESHOLD_DEGREES = 45.0;
  // HAROLD (D-32): the accumulated twist, in degrees in the instance's direction, that
  // must be reached — with the translation and pinch guards still holding — before the
  // matcher may claim the stream via startGesture(). Below this dead zone the motion
  // may still be a plain two-finger swipe, which must be left unlatched so the monitor
  // can delegate it whole (on the lock screen, that delegation IS the unlock).
  private static final double ROTATION_START_DEAD_ZONE_DEGREES = 15.0;
  // Below this inter-pointer distance (a multiple of the touch slop) the axis angle is
  // too noisy to read; samples are skipped until the fingers separate.
  private static final int MIN_AXIS_LENGTH_SLOP_MULTIPLIER = 2;
  // If the fingers' separation leaves this band relative to the anchor, the motion is a
  // pinch or a spread, not a rotation: cancel.
  private static final double MIN_AXIS_LENGTH_RATIO = 0.5;
  private static final double MAX_AXIS_LENGTH_RATIO = 2.0;
  // If the centroid travels farther than this (a multiple of the touch slop) before the
  // threshold is reached, the motion is a translation (a two-finger swipe): cancel.
  private static final int MAX_CENTROID_TRAVEL_SLOP_MULTIPLIER = 4;
  // Samples are taken at most every quarter centimeter of pointer travel, to keep angle
  // noise down (the MultiFingerSwipe sampling model).
  private static final float MIN_CM_BETWEEN_SAMPLES = 0.25f;

  @Direction private final int targetDirection;
  private final int[] pointerIds = new int[2];
  // The position of each pointer when the current anchor was set.
  private final PointF[] anchorPositions = {new PointF(), new PointF()};
  // The most recent sampled position of each pointer.
  private final PointF[] currentPositions = {new PointF(), new PointF()};
  private final PointF anchorCentroid = new PointF();

  private int touchSlop;
  private int tapTimeout;
  private float minPixelsBetweenSamples;

  private boolean tracking;
  private boolean primed;
  private boolean gestureStarted;
  private long firstDownTime;
  private double previousAxisAngleDegrees;
  private double accumulatedDegrees;
  private float anchorAxisLength;

  TwoFingerRotate(
      Context context,
      @Direction int direction,
      int gestureId,
      GestureMatcher.StateChangeListener listener,
      GestureMatcher.AnalyticsEventLogger logger) {
    super(gestureId, new Handler(context.getMainLooper()), listener, logger);
    targetDirection = direction;
    initializeViewConfigurationParameters(context);
    clear();
  }

  @Override
  public void onConfigurationChanged(Context context) {
    initializeViewConfigurationParameters(context);
  }

  private void initializeViewConfigurationParameters(Context context) {
    DisplayMetrics displayMetrics = context.getResources().getDisplayMetrics();
    minPixelsBetweenSamples =
        MIN_CM_BETWEEN_SAMPLES * (displayMetrics.xdpi / GestureUtils.CM_PER_INCH);
    tapTimeout = 2 * ViewConfiguration.getTapTimeout();
    touchSlop =
        ViewConfiguration.get(context).getScaledTouchSlop()
            * context.getResources().getInteger(R.integer.config_slop_default_multiplier);
  }

  @Override
  public void clear() {
    pointerIds[0] = INVALID_POINTER_ID;
    pointerIds[1] = INVALID_POINTER_ID;
    tracking = false;
    primed = false;
    gestureStarted = false;
    firstDownTime = Long.MAX_VALUE;
    previousAxisAngleDegrees = Double.NaN;
    accumulatedDegrees = 0;
    anchorAxisLength = Float.NaN;
    super.clear();
  }

  @Override
  protected void onDown(EventId eventId, MotionEvent event) {
    if (pointerIds[0] != INVALID_POINTER_ID) {
      // Inconsistent event stream.
      cancelGesture(event);
      return;
    }
    pointerIds[0] = event.getPointerId(event.getActionIndex());
    firstDownTime = event.getEventTime();
  }

  @Override
  protected void onPointerDown(EventId eventId, MotionEvent event) {
    if (event.getPointerCount() > 2 || pointerIds[0] == INVALID_POINTER_ID) {
      cancelGesture(event);
      return;
    }
    if (event.getEventTime() - firstDownTime > tapTimeout) {
      // The second finger arrived too late for a two-finger gesture — the family
      // convention, as in MultiFingerSwipe. This is a split-tap stream, not a rotation.
      cancelGesture(event);
      return;
    }
    pointerIds[1] = event.getPointerId(event.getActionIndex());
    int index0 = event.findPointerIndex(pointerIds[0]);
    int index1 = event.findPointerIndex(pointerIds[1]);
    if (index0 < 0 || index1 < 0) {
      cancelGesture(event);
      return;
    }
    anchor(
        event.getX(index0),
        event.getY(index0),
        event.getX(index1),
        event.getY(index1));
  }

  @Override
  protected void onMove(EventId eventId, MotionEvent event) {
    if (!tracking) {
      // Re-anchor after a mid-stream completion: when this matcher last stepped the
      // rotor, the monitor cleared every matcher while the fingers were still down, so
      // the rest of the rotation arrives as bare move events with no new down events.
      // Re-anchoring on the first two-pointer move is what lets one continuous twist
      // step the rotor repeatedly, like a knob.
      if (event.getPointerCount() == 2) {
        pointerIds[0] = event.getPointerId(0);
        pointerIds[1] = event.getPointerId(1);
        anchor(event.getX(0), event.getY(0), event.getX(1), event.getY(1));
      }
      return;
    }
    if (event.getPointerCount() != 2) {
      cancelGesture(event);
      return;
    }
    int index0 = event.findPointerIndex(pointerIds[0]);
    int index1 = event.findPointerIndex(pointerIds[1]);
    if (index0 < 0 || index1 < 0) {
      cancelGesture(event);
      return;
    }
    float x0 = event.getX(index0);
    float y0 = event.getY(index0);
    float x1 = event.getX(index1);
    float y1 = event.getY(index1);
    // Sample gate: ignore jitter until a pointer has actually travelled.
    if (Math.hypot(x0 - currentPositions[0].x, y0 - currentPositions[0].y)
            < minPixelsBetweenSamples
        && Math.hypot(x1 - currentPositions[1].x, y1 - currentPositions[1].y)
            < minPixelsBetweenSamples) {
      return;
    }
    currentPositions[0].set(x0, y0);
    currentPositions[1].set(x1, y1);
    // HAROLD (D-32): no startGesture() here. Claiming the stream at touch slop — before
    // the pattern is discriminated — latched the monitor's gestureStarted flag and
    // suppressed delegation of every plain two-finger swipe (fatally, the lock-screen
    // unlock swipe). The matcher stays in STATE_CLEAR until the discrimination check
    // below the guards.
    float axisLength = (float) Math.hypot(x1 - x0, y1 - y0);
    if (!primed) {
      // The fingers landed too close together to read an angle; prime now that they
      // have separated, without crediting any rotation.
      if (axisLength >= minAxisLength()) {
        anchorPositions[0].set(x0, y0);
        anchorPositions[1].set(x1, y1);
        anchorCentroid.set((x0 + x1) / 2, (y0 + y1) / 2);
        anchorAxisLength = axisLength;
        previousAxisAngleDegrees = axisAngleDegrees(x0, y0, x1, y1);
        primed = true;
      }
      return;
    }
    if (axisLength < minAxisLength()) {
      // The fingers have come together; the angle is unreadable. Un-prime so the next
      // separated sample takes a fresh reference instead of jumping.
      primed = false;
      previousAxisAngleDegrees = Double.NaN;
      return;
    }
    double angleDegrees = axisAngleDegrees(x0, y0, x1, y1);
    accumulatedDegrees += wrapDegrees(angleDegrees - previousAxisAngleDegrees);
    previousAxisAngleDegrees = angleDegrees;
    // Translation guard: a two-finger swipe drags the centroid; a rotation does not.
    if (Math.hypot((x0 + x1) / 2 - anchorCentroid.x, (y0 + y1) / 2 - anchorCentroid.y)
        > MAX_CENTROID_TRAVEL_SLOP_MULTIPLIER * touchSlop) {
      gestureMotionEventLog(VERBOSE, "Centroid travelled too far; not a rotation.");
      cancelGesture(event);
      return;
    }
    // Pinch/spread guard: a rotation keeps the fingers' separation roughly constant.
    double axisLengthRatio = axisLength / anchorAxisLength;
    if (axisLengthRatio < MIN_AXIS_LENGTH_RATIO || axisLengthRatio > MAX_AXIS_LENGTH_RATIO) {
      gestureMotionEventLog(VERBOSE, "Pointer separation changed too much; not a rotation.");
      cancelGesture(event);
      return;
    }
    // HAROLD (D-32): the pattern is now discriminated — real accumulated twist in this
    // instance's direction past the dead zone, with the translation and pinch guards
    // above still holding — so the matcher may finally claim the stream.
    if (!gestureStarted
        && accumulatedDegrees * targetDirection >= ROTATION_START_DEAD_ZONE_DEGREES) {
      gestureStarted = true;
      startGesture(event);
    }
    if (accumulatedDegrees * targetDirection >= ROTATION_THRESHOLD_DEGREES) {
      completeGesture(eventId, event);
    }
  }

  @Override
  protected void onPointerUp(EventId eventId, MotionEvent event) {
    if (tracking || pointerIds[0] != INVALID_POINTER_ID) {
      // A finger lifted before the threshold: the rotation is over. Pass the stream
      // through (plan: cancel on either pointer lifting).
      cancelGesture(event);
    }
  }

  @Override
  protected void onUp(EventId eventId, MotionEvent event) {
    if (tracking) {
      cancelGesture(event);
    }
    // Not tracking: leave the matcher clear for the next stream (the MultiFingerSwipe
    // convention — cancelling on every up event would delay re-detection).
  }

  /** Sets the reference frame for a new rotation stream (or a re-anchor after a step). */
  private void anchor(float x0, float y0, float x1, float y1) {
    anchorPositions[0].set(x0, y0);
    anchorPositions[1].set(x1, y1);
    currentPositions[0].set(x0, y0);
    currentPositions[1].set(x1, y1);
    anchorCentroid.set((x0 + x1) / 2, (y0 + y1) / 2);
    tracking = true;
    accumulatedDegrees = 0;
    float axisLength = (float) Math.hypot(x1 - x0, y1 - y0);
    if (axisLength >= minAxisLength()) {
      anchorAxisLength = axisLength;
      previousAxisAngleDegrees = axisAngleDegrees(x0, y0, x1, y1);
      primed = true;
    } else {
      anchorAxisLength = Float.NaN;
      previousAxisAngleDegrees = Double.NaN;
      primed = false;
    }
  }

  private float minAxisLength() {
    return MIN_AXIS_LENGTH_SLOP_MULTIPLIER * touchSlop;
  }

  private static double axisAngleDegrees(float x0, float y0, float x1, float y1) {
    // Screen coordinates: y grows downward, so this angle grows clockwise on screen.
    // The angle of the axis is independent of which pointer is first — reversing the
    // axis adds 180 degrees to every reading and cancels out of the deltas.
    return Math.toDegrees(Math.atan2(y1 - y0, x1 - x0));
  }

  private static double wrapDegrees(double degrees) {
    double wrapped = degrees % 360.0;
    if (wrapped > 180.0) {
      wrapped -= 360.0;
    } else if (wrapped < -180.0) {
      wrapped += 360.0;
    }
    return wrapped;
  }

  @Override
  protected String getGestureName() {
    return targetDirection == DIRECTION_FORWARD
        ? "Two-Finger Rotate Forward"
        : "Two-Finger Rotate Backward";
  }

  @Override
  public String toString() {
    StringBuilder builder = new StringBuilder(super.toString());
    if (getState() != STATE_GESTURE_CANCELED) {
      builder.append(", AccumulatedDegrees: ").append(accumulatedDegrees);
    }
    return builder.toString();
  }
}
