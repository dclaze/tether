package chat.dclaze.tether.browser;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.Button;

/** Compact share action, expanding only when a viewer session has visible status. */
final class ShareAction extends Button {
    ShareAction(Context context) {
        super(context);
        setMinWidth(0);
        setMinimumWidth(0);
        setStatus("Share");
    }

    void setStatus(String status) {
        boolean idle = "Share".equals(status);
        setContentDescription(status);
        setTooltipText(status);
        setText(idle ? "" : status);
        setCompoundDrawablesRelativeWithIntrinsicBounds(idle ? R.drawable.ic_share : 0, 0, 0, 0);
        int padding = dp(idle ? 12 : 4);
        setPadding(padding, 0, padding, 0);
        ViewGroup.LayoutParams layout = getLayoutParams();
        if (layout != null) {
            int width = dp(idle ? 48 : 112);
            if (layout.width != width) {
                layout.width = width;
                setLayoutParams(layout);
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
