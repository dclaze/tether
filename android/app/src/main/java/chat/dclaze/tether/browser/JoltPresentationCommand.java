package chat.dclaze.tether.browser;

final class JoltPresentationCommand {
    static final int SET_UPDATING = 1, SHOW_PROMPT = 2, CLEAR_PROMPT = 3, REACT = 4;
    final int operation;
    final boolean updating;
    final JoltPrompt prompt;

    private JoltPresentationCommand(int operation, boolean updating, JoltPrompt prompt) {
        this.operation = operation;
        this.updating = updating;
        this.prompt = prompt;
    }

    static JoltPresentationCommand decode(int senderUid, int ownUid, int operation, int value) {
        if (senderUid != ownUid) return null;
        switch (operation) {
            case SET_UPDATING:
                return value == 0 || value == 1 ? new JoltPresentationCommand(operation, value == 1, null) : null;
            case SHOW_PROMPT:
                JoltPrompt prompt = JoltPrompt.fromCode(value);
                return prompt == null ? null : new JoltPresentationCommand(operation, false, prompt);
            case REACT:
                return value == 0 ? new JoltPresentationCommand(operation, false, null) : null;
            case CLEAR_PROMPT:
                return value == 0 ? new JoltPresentationCommand(operation, false, null) : null;
            default:
                return null;
        }
    }
}
