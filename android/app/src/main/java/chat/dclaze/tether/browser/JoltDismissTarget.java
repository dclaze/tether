package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

final class JoltDismissTarget extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private boolean highlighted;

    JoltDismissTarget(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setHighlighted(boolean value) {
        if (highlighted != value) { highlighted = value; invalidate(); }
    }

    @Override protected void onDraw(Canvas canvas) {
        float centerX = getWidth() / 2f, centerY = 50 * density;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(highlighted ? Color.rgb(120, 58, 153) : Color.argb(230, 45, 28, 57));
        canvas.drawCircle(centerX, centerY, 44 * density, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2 * density);
        paint.setColor(highlighted ? Color.WHITE : Color.rgb(218, 188, 229));
        canvas.drawCircle(centerX, centerY, 44 * density, paint);
        paint.setStrokeWidth(3 * density);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawLine(centerX - 11 * density, centerY - 11 * density, centerX + 11 * density, centerY + 11 * density, paint);
        canvas.drawLine(centerX + 11 * density, centerY - 11 * density, centerX - 11 * density, centerY + 11 * density, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(13 * density);
        paint.setColor(Color.WHITE);
        canvas.drawText("Dismiss", centerX, 111 * density, paint);
    }
}
