package chat.dclaze.tether.browser;

final class JoltPresentationCommand {
    static final int SET_UPDATING = 1, SHOW_PROMPT = 2, CLEAR_PROMPT = 3, REACT = 4, SHOW_AGENT_MESSAGE = 5, CLEAR_AGENT_MESSAGE = 6;
    final int operation;
    final boolean updating;
    final JoltPrompt prompt;
    final String message;

    private JoltPresentationCommand(int operation, boolean updating, JoltPrompt prompt) { this(operation, updating, prompt, null); }

    private JoltPresentationCommand(int operation, boolean updating, JoltPrompt prompt, String message) {
        this.operation = operation;
        this.updating = updating;
        this.prompt = prompt;
        this.message = message;
    }

    static JoltPresentationCommand decode(int senderUid, int ownUid, int operation, int value) { return decode(senderUid, ownUid, operation, value, null); }

    static JoltPresentationCommand decode(int senderUid, int ownUid, int operation, int value, String message) {
        if (senderUid != ownUid) return null;
        if (operation == SHOW_AGENT_MESSAGE) return value == 0 && validMessage(message) ? new JoltPresentationCommand(operation, false, null, message) : null;
        if (message != null) return null;
        switch (operation) {
            case SET_UPDATING:
                return value == 0 || value == 1 ? new JoltPresentationCommand(operation, value == 1, null) : null;
            case SHOW_PROMPT:
                JoltPrompt prompt = JoltPrompt.fromCode(value);
                return prompt == null ? null : new JoltPresentationCommand(operation, false, prompt);
            case CLEAR_AGENT_MESSAGE:
            case REACT:
                return value == 0 ? new JoltPresentationCommand(operation, false, null) : null;
            case CLEAR_PROMPT:
                return value == 0 ? new JoltPresentationCommand(operation, false, null) : null;
            default:
                return null;
        }
    }
    static boolean validMessage(String message) {
        if (message == null || message.isEmpty() || message.length() > 200) return false;
        for (int offset = 0; offset < message.length();) {
            int code = message.codePointAt(offset);
            if (Character.isISOControl(code) || (code >= 0xd800 && code <= 0xdfff) || (code >= 0x202a && code <= 0x202e) || (code >= 0x2066 && code <= 0x2069)) return false;
            offset += Character.charCount(code);
        }
        return true;
    }
}
