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

package com.google.android.accessibility.talkback.actor;

import static com.google.android.accessibility.talkback.Feedback.PassThroughMode.Action.DIRECT_TOUCH_ENTER;
import static com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;

import android.content.Context;
import android.content.DialogInterface;
import com.google.android.accessibility.talkback.Feedback;
import com.google.android.accessibility.talkback.Pipeline;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.dialog.FirstTimeUseDialog;

/**
 * HAROLD (layer 4, Batch O): the first-use education dialog for Direct Touch (spec
 * section 5.3), modeled on {@link PassThroughModeDialog}. It fires the first time a
 * session is entered from the rotor or the Harold menu; confirming enters the session.
 * Entering from the Direct Touch Apps list does not show it — that page explains the
 * feature itself.
 */
public class DirectTouchDialog extends FirstTimeUseDialog {
  private Pipeline.FeedbackReturner pipeline;

  public DirectTouchDialog(Context context) {
    super(
        context,
        /* showDialogPreference= */ R.string.pref_show_direct_touch_dialog,
        /* dialogTitleResId= */ R.string.dialog_title_direct_touch,
        /* dialogMainMessageResId= */ R.string.dialog_message_direct_touch,
        /* checkboxTextResId= */ R.string.always_show_this_message_label);
  }

  @Override
  public void setPipeline(Pipeline.FeedbackReturner pipeline) {
    this.pipeline = pipeline;
  }

  @Override
  public void handleDialogClick(int buttonClicked) {
    super.handleDialogClick(buttonClicked);
    if (buttonClicked == DialogInterface.BUTTON_POSITIVE && pipeline != null) {
      // The user confirmed: enter the session the toggle asked for.
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.passThroughMode(DIRECT_TOUCH_ENTER));
    }
  }
}
