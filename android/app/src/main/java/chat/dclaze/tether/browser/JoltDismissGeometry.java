package chat.dclaze.tether.browser;

final class JoltDismissGeometry {
    final int left, top;
    private final float centerX, centerY, radius;

    JoltDismissGeometry(int screenWidth, int screenHeight, int width, int height, int bottomMargin, int circleY, int radius) {
        left = Math.max(0, (screenWidth - width) / 2);
        top = Math.max(0, screenHeight - height - bottomMargin);
        centerX = left + width / 2f;
        centerY = top + circleY;
        this.radius = radius;
    }

    boolean contains(float x, float y) {
        float dx = x - centerX, dy = y - centerY;
        return dx * dx + dy * dy <= radius * radius;
    }
}
