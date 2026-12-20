package chat.dclaze.tether.browser;

import java.util.Arrays;

public final class JoltPresentationTest {
    public static void main(String[] args) {
        for (JoltPrompt prompt : JoltPrompt.values()) {
            check(JoltPrompt.fromCode(prompt.code) == prompt, "prompt codes must round-trip");
            check(prompt.text.length() <= 64 && !prompt.text.contains("\n"), "prompts must be short single-line presets");
        }
        check(JoltPrompt.fromCode(-1) == null && JoltPrompt.fromCode(999) == null, "unknown prompt codes must be rejected");
        int ownUid = 10123;
        check(JoltPresentationCommand.decode(ownUid + 1, ownUid, JoltPresentationCommand.SHOW_PROMPT, JoltPrompt.REVIEW.code) == null,
            "another UID must not display a prompt");
        check(JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.SHOW_PROMPT, 999) == null,
            "unknown prompt payloads must be rejected");
        check(JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.SET_UPDATING, 2) == null,
            "invalid update values must be rejected");
        check(JoltPresentationCommand.decode(ownUid, ownUid, 999, 0) == null,
            "unknown operations must be rejected");
        JoltPresentationCommand prompt = JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.SHOW_PROMPT, JoltPrompt.REVIEW.code);
        check(prompt != null && prompt.prompt == JoltPrompt.REVIEW, "an authorized known prompt must be delivered");
        JoltPresentationCommand update = JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.SET_UPDATING, 1);
        check(update != null && update.updating, "an authorized update must be enabled");
        check(JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.CLEAR_PROMPT, 0) != null,
            "an authorized caller must be able to clear the prompt");
        JoltPresentationCommand agentMessage = JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.SHOW_AGENT_MESSAGE, 0, "Agent message");
        check(agentMessage != null && agentMessage.message.equals("Agent message"), "authorized bounded agent message");
        check(JoltPresentationCommand.decode(ownUid + 1, ownUid, JoltPresentationCommand.SHOW_AGENT_MESSAGE, 0, "Agent message") == null, "reject external sender");
        check(JoltPresentationCommand.decode(ownUid, ownUid, JoltPresentationCommand.SHOW_AGENT_MESSAGE, 0, "bad\nline") == null, "reject multiline message");
        float[] first = new float[24], second = new float[24];
        JoltElectricFrame.fill(0, true, first);
        JoltElectricFrame.fill(280, true, second);
        check(!Arrays.equals(first, second), "updating sparks must move over time");
        for (float coordinate : first) check(coordinate >= 0 && coordinate <= 1, "sparks must stay inside Jolt's window");
        JoltElectricFrame.fill(0, false, first);
        JoltElectricFrame.fill(280, false, second);
        check(Arrays.equals(first, second), "reduced motion must produce a stationary update indicator");
        System.out.println("Jolt presentation: prompt and animation checks passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
