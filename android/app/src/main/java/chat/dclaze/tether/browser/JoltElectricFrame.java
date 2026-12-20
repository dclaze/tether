package chat.dclaze.tether.browser;

final class JoltElectricFrame {
    private static final float[] SPARKS = {
        .08f, .21f, .16f, .25f, .10f, .29f, .18f, .34f,
        .83f, .14f, .90f, .20f, .84f, .23f, .92f, .29f,
        .10f, .69f, .17f, .74f, .11f, .78f, .19f, .83f
    };

    static void fill(long elapsed, boolean motionAllowed, float[] coordinates) {
        for (int index = 0; index < SPARKS.length; index++) {
            float drift = motionAllowed ? (float)Math.sin(elapsed / 140.0 + index / 8.0 * 2) * .014f : 0;
            coordinates[index] = SPARKS[index] + drift;
        }
    }
}
