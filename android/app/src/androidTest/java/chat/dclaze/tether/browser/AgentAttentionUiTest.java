package chat.dclaze.tether.browser;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.reflect.Field;
import org.json.JSONArray;

@SuppressWarnings("deprecation")
public final class AgentAttentionUiTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public AgentAttentionUiTest() { super(MainActivity.class); }

    public void testApprovedContentReactsAndKeepsDecisionControlsUsable() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
            .putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
        MainActivity activity = getActivity();
        AgentRendezvous.Listener listener = (AgentRendezvous.Listener) field(activity, "agentListener");
        TextView message = (TextView) field(activity, "agentMessage");
        View row = (View) field(activity, "agentMessageRow");
        View replyActions = (View) field(activity, "agentReplyActions");
        JoltView homeJolt = (JoltView) field(activity, "homeJolt");
        JoltView toolbarJolt = (JoltView) field(activity, "joltButton");
        Field animateUntil = JoltView.class.getDeclaredField("animateUntil");
        animateUntil.setAccessible(true);
        JSONArray choices = new JSONArray().put("Yes").put("No");
        String source = "root = Card([text])\ntext = TextContent(\"Fixture decision\")";
        getInstrumentation().runOnMainSync(() -> {
            assertFalse(row.isShown());
            assertTrue(listener.onDecision(source, choices));
            assertFalse(row.isShown());
            assertTrue(((View) field(activity, "cardTitle")).isShown());
            assertFalse("Automatic activity must stay compact", replyActions.isShown());
            LinearLayout automaticCard = (LinearLayout) field(activity, "interactiveSurface");
            assertEquals(1, automaticCard.getChildCount());
            assertTrue(((View) field(activity, "browserBack")).performClick());
            assertFalse("Closing the card must clear its automatic cue", row.isShown());
            expireReaction(animateUntil, homeJolt);
            assertTrue(listener.onCanvasAction("jolt_message", "Please review this with me."));
            assertTrue(row.isShown());
            assertTrue("Authored messages retain their controls", replyActions.isShown());
            assertTrue(message.getText().toString().contains("Please review this with me."));
            assertReacting(animateUntil, homeJolt);
            expireReaction(animateUntil, toolbarJolt);
            assertTrue(listener.onDecision(source, choices));
            assertTrue(message.getText().toString().contains("Choose · Fixture decision"));
            assertFalse(message.getText().toString().contains("Please review this with me."));
            assertFalse("Decision takes priority", replyActions.isShown());
            assertTrue(message.getContentDescription().toString().contains("Fixture decision"));
            assertReacting(animateUntil, toolbarJolt);
            expireReaction(animateUntil, toolbarJolt);
            assertTrue(listener.onCanvasAction("jolt_message", "Review the options carefully."));
            assertTrue(message.getText().toString().contains("Review the options carefully."));
            assertTrue(replyActions.isShown());
            assertReacting(animateUntil, toolbarJolt);
            assertTrue(((View) field(activity, "browserBack")).performClick());
            assertFalse(message.getText().toString().contains("needs a choice"));
            assertTrue(message.getText().toString().contains("Review the options carefully."));
            assertTrue(listener.onCanvasAction("show_home", ""));
            assertTrue(message.getText().toString().contains("Your agent opened Tether home."));
            listener.onState("stopped");
            assertFalse(row.isShown());
            assertFalse(replyActions.isShown());
        });
        context.stopService(new Intent(context, JoltService.class));
    }

    private Object field(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private void expireReaction(Field field, JoltView jolt) {
        try { field.setLong(jolt, 0); }
        catch (IllegalAccessException failure) { throw new AssertionError(failure); }
    }

    private void assertReacting(Field field, JoltView jolt) {
        try {
            if (jolt.acceptsMotion()) assertTrue("Visible Jolt must schedule its procedural reaction", field.getLong(jolt) > SystemClock.uptimeMillis());
        } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
    }

    public void testConnectedWorkspaceClearsDraftOnDisconnect() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
            .putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
        MainActivity activity = getActivity();
        AgentRendezvous.Listener listener = (AgentRendezvous.Listener) field(activity, "agentListener");
        View workspace = (View) field(activity, "workspace");
        TextView task = (TextView) field(activity, "taskInput");
        getInstrumentation().runOnMainSync(() -> {
            assertFalse(workspace.isShown());
            listener.onState("connected:direct:session");
            assertTrue(workspace.isShown());
            assertTrue(task.isShown());
        });
        getInstrumentation().waitForIdleSync();
        SystemClock.sleep(600);
        android.graphics.Bitmap shot = getInstrumentation().getUiAutomation().takeScreenshot();
        try (java.io.FileOutputStream output = activity.openFileOutput("workspace.png", Context.MODE_PRIVATE)) {
            shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output);
        } finally { shot.recycle(); }
        getInstrumentation().runOnMainSync(() -> {
            task.setText("draft");
            listener.onState("stopped");
            assertFalse(workspace.isShown());
            assertEquals("", task.getText().toString());
        });
    }
}
