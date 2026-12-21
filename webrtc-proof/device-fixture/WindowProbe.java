package org.tether.test.clipboard;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

/** Inspect interactive windows, including the non-focused floating Jolt overlay. */
public final class WindowProbe extends Instrumentation {
    private String expected;
    private String bounds;
    @Override public void onCreate(Bundle arguments) {
        expected = arguments.getString("expected");
        start();
    }

    @Override public void onStart() {
        boolean found = false;
        UiAutomation automation = getUiAutomation();
        AccessibilityServiceInfo info = automation.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        automation.setServiceInfo(info);
        for (int attempt = 0; attempt < 30 && !found; attempt++) {
            for (AccessibilityWindowInfo window : automation.getWindows()) {
                AccessibilityNodeInfo root = window.getRoot();
                if (contains(root)) { found = true; break; }
            }
            if (!found) SystemClock.sleep(150);
        }
        Bundle result = new Bundle();
        result.putString("visible", Boolean.toString(found));
        if (bounds != null) result.putString("bounds", bounds);
        finish(found ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private boolean contains(AccessibilityNodeInfo node) {
        if (node == null || expected == null) return false;
        CharSequence text = node.getText(), description = node.getContentDescription();
        if (node.isVisibleToUser() && node.getPackageName() != null && "chat.dclaze.tether.browser.jolt2".contentEquals(node.getPackageName())
            && (expected.contentEquals(text == null ? "" : text) || (description != null && description.toString().contains(expected)))) {
            android.graphics.Rect rectangle = new android.graphics.Rect();
            node.getBoundsInScreen(rectangle);
            bounds = rectangle.left + "," + rectangle.top + "," + rectangle.right + "," + rectangle.bottom;
            return true;
        }
        for (int index = 0; index < node.getChildCount(); index++) if (contains(node.getChild(index))) return true;
        return false;
    }
}
