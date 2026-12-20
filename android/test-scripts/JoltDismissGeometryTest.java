package chat.dclaze.tether.browser;

public final class JoltDismissGeometryTest {
    public static void main(String[] args) {
        JoltDismissGeometry target = new JoltDismissGeometry(1080, 1920, 288, 232, 24, 100, 120);
        check(target.left == 396 && target.top == 1664, "target should sit at the center bottom");
        check(target.contains(540, 1764), "the target center should dismiss");
        check(target.contains(660, 1764), "the visible target boundary should dismiss");
        check(!target.contains(661, 1764), "releasing beside the target should not dismiss");
        check(!target.contains(540, 1885), "releasing below the target should not dismiss");
        JoltDismissGeometry small = new JoltDismissGeometry(200, 180, 288, 232, 24, 100, 120);
        check(small.left == 0 && small.top == 0, "small displays must not create negative window coordinates");
        System.out.println("Jolt dismissal geometry: 6 checks passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
