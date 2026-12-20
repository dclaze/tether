package chat.dclaze.tether.browser;

public enum JoltPrompt {
    REVIEW(1, "Ready to review?"),
    CONTINUE(2, "Open tether to continue."),
    UPDATE_READY(3, "Update ready to review."),
    UPDATE_NEEDS_ATTENTION(4, "Update needs your attention."),
    CONNECTION_REVIEW(5, "Review connection request?"),
    SHARING_REVIEW(6, "Review sharing request?");

    final int code;
    final String text;

    JoltPrompt(int code, String text) { this.code = code; this.text = text; }

    static JoltPrompt fromCode(int code) {
        for (JoltPrompt prompt : values()) if (prompt.code == code) return prompt;
        return null;
    }
}
