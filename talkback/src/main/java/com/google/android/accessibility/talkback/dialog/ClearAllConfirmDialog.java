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

package com.google.android.accessibility.talkback.dialog;

import android.content.Context;
import android.content.DialogInterface;
import android.view.LayoutInflater;
import android.view.View;
import androidx.annotation.Nullable;
import com.google.android.accessibility.talkback.Pipeline.FeedbackReturner;
import com.google.android.accessibility.talkback.R;

/**
 * HAROLD: confirmation shown before the Notification Center's clear-all actually clears
 * (James, 2026-12-01/02). The question is James's exact wording; the buttons are "Yes" on
 * the left and "No" on the right, as he fixed them.
 *
 * <p>Button-slot note: in a Material alert dialog the NEGATIVE button renders on the left
 * (start) and the POSITIVE button on the right (end). To put "Yes" on the left and "No" on
 * the right, "Yes" is assigned to the negative slot and "No" to the positive slot, and
 * {@link #handleDialogClick} maps them back: BUTTON_NEGATIVE here means the user chose
 * "Yes" (confirm the clear); BUTTON_POSITIVE means "No" (leave everything untouched). Read
 * the mapping below before touching this class.
 *
 * <p>STATUS: this dialog is complete but NOT YET WIRED. The interception that shows it —
 * matching the SystemUI clear-all node inside {@code NodeActionPerformer} and swallowing
 * the click — is gated on a live SystemUI node-tree capture from James's Pixel, per the
 * layer-2 plan. Do not wire a matcher from screenshots or AOSP memory: identification must
 * be conservative and fail open (a click that is not confidently the clear-all control is
 * performed normally, never eaten). When the matcher lands, it constructs this dialog with
 * a confirm callback that re-acquires the clear-all node fresh (the captured node may be
 * recycled) and clicks it; if re-acquisition fails, nothing is cleared and Harold reports
 * what did not clear and why, per James's Q7 ruling.
 */
public class ClearAllConfirmDialog extends BaseDialog {

  private final Runnable onConfirm;

  /**
   * @param onConfirm run only when the user chooses "Yes". Choosing "No", pressing Back, or
   *     the screen-off auto-cancel all leave the notifications untouched and run nothing.
   */
  public ClearAllConfirmDialog(
      Context context, @Nullable FeedbackReturner pipeline, Runnable onConfirm) {
    super(context, R.string.harold_clear_all_confirm_question, pipeline);
    this.onConfirm = onConfirm;
    // "Yes" on the left = the negative slot; "No" on the right = the positive slot.
    setNegativeButtonStringRes(R.string.harold_dialog_yes);
    setPositiveButtonStringRes(R.string.harold_dialog_no);
    setRestoreFocus(true);
  }

  @Override
  public void handleDialogClick(int buttonClicked) {
    // Inverted on purpose (see class javadoc): the left "Yes" reports BUTTON_NEGATIVE.
    if (buttonClicked == DialogInterface.BUTTON_NEGATIVE) {
      onConfirm.run();
    }
    // BUTTON_POSITIVE is "No": do nothing — notifications stay exactly as they were.
  }

  @Override
  public void handleDialogDismiss() {
    // Dismissal without a choice (Back, screen-off auto-cancel) is a "No".
  }

  @Override
  public String getMessageString() {
    // The question itself is the dialog title; no separate message body.
    return null;
  }

  @Override
  public View getCustomizedView(LayoutInflater inflater) {
    return null;
  }
}
