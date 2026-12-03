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

package com.google.android.accessibility.talkback.preference.base;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import androidx.preference.PreferenceCategory;
import com.google.android.accessibility.material.preference.AccessibilitySuiteCheckBoxPreference;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Harold's Direct Touch Apps page (layer 4, Batch O; Direct Touch spec section 5.1): one
 * checkbox per launchable app, in alphabetical order. A checked app gets a Direct Touch
 * session automatically when it comes to the foreground. Nothing is checked by default:
 * listing an app here is the user's informed choice, so auto-entry never shows the
 * first-use education dialog (spec section 5.3).
 *
 * <p>Modeled on {@link RotorItemsFragment}: rows are non-persistent preferences built at
 * runtime, and every change is written immediately to the string-set preference {@code
 * pref_harold_direct_touch_apps_key} in the device-protected default store — the same
 * store PassThroughModeActor reads, and one the settings Reset sweep (Batch I) covers.
 * Harold's own package is never listed: a session must not auto-start over Harold's own
 * settings.
 */
public class DirectTouchAppsFragment extends TalkbackBaseFragment {

  private @Nullable Context context;
  private @Nullable PreferenceCategory appsCategory;

  public DirectTouchAppsFragment() {
    super(R.xml.direct_touch_apps_preferences);
  }

  @Override
  public CharSequence getTitle() {
    return getText(R.string.title_harold_direct_touch_apps);
  }

  @Override
  public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
    super.onCreatePreferences(savedInstanceState, rootKey);
    context = getContext();
    if (context == null) {
      return;
    }
    appsCategory =
        (PreferenceCategory)
            findPreference(getString(R.string.pref_harold_direct_touch_apps_category_key));
    refreshApps();
  }

  /** Rebuilds the app rows from the installed launchable apps and the stored set. */
  private void refreshApps() {
    if (context == null || appsCategory == null) {
      return;
    }
    appsCategory.removeAll();
    Set<String> listedApps = loadListedApps();
    int order = 0;
    for (Map.Entry<String, String> app : loadLaunchableApps().entrySet()) {
      final String packageName = app.getKey();
      AccessibilitySuiteCheckBoxPreference appPreference =
          new AccessibilitySuiteCheckBoxPreference(context) {
            @Override
            protected void onClick() {
              // Replace the checkbox's native toggle: membership in the stored set is
              // the state, written immediately (the RotorItemsFragment pattern).
              toggleApp(packageName);
            }
          };
      appPreference.setPersistent(false);
      appPreference.setKey("harold_direct_touch_app_" + packageName);
      appPreference.setTitle(app.getValue());
      appPreference.setSummary(packageName);
      appPreference.setChecked(listedApps.contains(packageName));
      appPreference.setOrder(order++);
      appsCategory.addPreference(appPreference);
    }
  }

  /** Launchable apps as package name → label, sorted by label; Harold itself excluded. */
  private Map<String, String> loadLaunchableApps() {
    PackageManager packageManager = context.getPackageManager();
    Intent launcherIntent =
        new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
    List<ResolveInfo> resolvedApps = packageManager.queryIntentActivities(launcherIntent, 0);
    Map<String, String> appsByPackage = new LinkedHashMap<>();
    for (ResolveInfo resolveInfo : resolvedApps) {
      if (resolveInfo.activityInfo == null) {
        continue;
      }
      String packageName = resolveInfo.activityInfo.packageName;
      if (packageName == null || packageName.equals(context.getPackageName())) {
        continue;
      }
      if (!appsByPackage.containsKey(packageName)) {
        appsByPackage.put(packageName, resolveInfo.loadLabel(packageManager).toString());
      }
    }
    List<Map.Entry<String, String>> sortedApps = new ArrayList<>(appsByPackage.entrySet());
    sortedApps.sort(
        (first, second) -> {
          int byLabel = String.CASE_INSENSITIVE_ORDER.compare(first.getValue(), second.getValue());
          return byLabel != 0 ? byLabel : first.getKey().compareTo(second.getKey());
        });
    Map<String, String> result = new LinkedHashMap<>();
    for (Map.Entry<String, String> app : sortedApps) {
      result.put(app.getKey(), app.getValue());
    }
    return result;
  }

  private Set<String> loadListedApps() {
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(context);
    Set<String> stored =
        prefs.getStringSet(getString(R.string.pref_harold_direct_touch_apps_key), null);
    return stored == null ? new HashSet<>() : new HashSet<>(stored);
  }

  /** Flips one app's membership in the stored set, saves, and rebuilds the rows. */
  private void toggleApp(String packageName) {
    if (context == null) {
      return;
    }
    Set<String> listedApps = loadListedApps();
    if (!listedApps.remove(packageName)) {
      listedApps.add(packageName);
    }
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(context);
    prefs
        .edit()
        .putStringSet(getString(R.string.pref_harold_direct_touch_apps_key), listedApps)
        .apply();
    refreshApps();
  }
}
