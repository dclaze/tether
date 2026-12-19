package chat.dclaze.tether.browser;

final class JoltCore {
    static { System.loadLibrary("jolt_core"); }
    static native void frame(float[] out, float seconds, float tiltX, float tiltY, float energy);
    static native void grains(float[] out);
    private JoltCore() {}
}
