package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

final class JoltSpeechBubble extends LinearLayout {
    JoltSpeechBubble(Context context, JoltPrompt prompt) { this(context, prompt.text); }

    JoltSpeechBubble(Context context, String text) {
        super(context);
        float density = getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding((int)(14 * density), (int)(10 * density), (int)(14 * density), (int)(10 * density));
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.rgb(250, 243, 255));
        background.setCornerRadius(16 * density);
        background.setStroke(Math.max(1, (int)(2 * density)), Color.rgb(151, 92, 177));
        setBackground(background);
        TextView message = new TextView(context);
        message.setText(text);
        message.setTextColor(Color.rgb(49, 28, 59));
        message.setTextSize(15);
        message.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        addView(message);
        TextView action = new TextView(context);
        action.setText("Tap to open tether");
        action.setTextColor(Color.rgb(105, 55, 131));
        action.setTextSize(12);
        addView(action);
        setContentDescription(text + " Tap to open tether.");
    }
}
