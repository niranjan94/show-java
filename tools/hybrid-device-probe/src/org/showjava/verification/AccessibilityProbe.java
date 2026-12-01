package org.showjava.verification;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;

public final class AccessibilityProbe extends Instrumentation {
    private static final String PACKAGE = "com.njlabs.showjava";
    private static final String WORKER = PACKAGE + ":" + PACKAGE + ".hybrid.hermes.HermesWorkerService:hermes_";
    private Bundle args;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        args = arguments;
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        try {
            var ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            if (ui == null) throw new IllegalStateException("UI automation is unavailable");
            switch (args.getString("mode", "talkback")) {
                case "cancel": cancel(ui, false); break;
                case "interrupt": cancel(ui, true); break;
                case "measure": measure(ui); break;
                default: talkBack(ui);
            }
            result.putString("result", "PASS");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError error) {
            result.putString("result", error.toString());
            for (var trace : error.getStackTrace()) {
                if (trace.getClassName().equals(getClass().getName())) {
                    result.putString("location", trace.toString());
                    break;
                }
            }
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void talkBack(UiAutomation ui) throws Exception {
        var manager = (AccessibilityManager) getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (!manager.isTouchExplorationEnabled()) throw new AssertionError("TalkBack touch exploration disabled");
        var label = args.getString("focus");
        var destination = args.getString("destination");
        var position = new Rect();
        var target = waitFor(ui, node -> labelled(node, label), 10_000);
        target.getBoundsInScreen(position);
        AccessibilityNodeInfo focus = accessibilityFocus(ui);
        if (find(focus, node -> labelled(node, label)) == null) {
            try {
                ui.executeAndWaitForEvent(
                    () -> gesture("focusTap", position),
                    event -> event.getEventType() == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
                        && (event.getText().toString().contains(label)
                        || hasText(event.getContentDescription(), label)
                        || find(event.getSource(), node -> labelled(node, label)) != null),
                    5_000);
            } catch (java.util.concurrent.TimeoutException timeout) {
                var found = accessibilityFocus(ui);
                String actual = found == null ? "none" : found.getText() + " / " + found.getContentDescription();
                throw new AssertionError("Expected TalkBack focus on " + label + ", current focus is " + actual, timeout);
            }
            focus = accessibilityFocus(ui);
        }
        var matched = find(focus, node -> labelled(node, label));
        if (matched == null) throw new AssertionError("Focus was not retained on " + label);
        var focused = new Bundle();
        focused.putString("focused", String.valueOf(matched.getText()));
        focused.putString("description", String.valueOf(matched.getContentDescription()));
        sendStatus(2, focused);
        if (find(ui.getRootInActiveWindow(), node -> labelled(node, destination)) != null) {
            throw new AssertionError("Single tap activated the TalkBack target");
        }
        gesture("activateDoubleTap", position);
        waitFor(ui, node -> labelled(node, destination), 10_000);
    }


    private void measure(UiAutomation ui) {
        var target = waitFor(ui, node -> labelled(node, args.getString("focus")), 10_000);
        while (target != null && !target.isClickable()) target = target.getParent();
        long started = SystemClock.elapsedRealtimeNanos();
        if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            throw new AssertionError("Cannot start measured operation");
        }
        waitFor(ui, node -> labelled(node, args.getString("destination")), 30_000);
        long millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000;
        var measured = new Bundle();
        measured.putString("milliseconds", String.valueOf(millis));
        sendStatus(2, measured);
    }

    private void cancel(UiAutomation ui, boolean interrupt) throws IOException {
        var label = args.getString("focus");
        var target = waitFor(ui, node -> labelled(node, label), 10_000);
        while (target != null && !target.isClickable()) target = target.getParent();
        if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            throw new AssertionError("Cannot start Hermes request");
        }
        var worker = waitForWorker(ui);
        var spawned = new Bundle();
        spawned.putString("worker", worker);
        sendStatus(2, spawned);
        if (interrupt) {
            String pid = worker.split("\\s+")[1];
            if (!pid.matches("[0-9]+")) throw new AssertionError("Invalid worker PID");
            String result = shell(ui, "am crash " + pid);
            if (result.contains("Error") || result.contains("Exception")) throw new AssertionError(result);
        } else {
            var cancel = waitFor(ui, node -> labelled(node, "Cancel disassembly"), 6_000);
            while (cancel != null && !cancel.isClickable()) cancel = cancel.getParent();
            if (cancel == null || !cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                throw new AssertionError("Cannot cancel Hermes request");
            }
        }
        waitFor(ui, node -> labelled(node, "Hermes disassembly was interrupted."), 10_000);
    }

    private static String waitForWorker(UiAutomation ui) throws IOException {
        long deadline = SystemClock.uptimeMillis() + 8_000;
        while (SystemClock.uptimeMillis() < deadline) {
            for (var line : shell(ui, "ps -A -o USER,PID,ARGS").split("\\n")) {
                var fields = line.trim().split("\\s+", 3);
                if (fields.length == 3 && fields[0].startsWith("u0_i") && fields[2].startsWith(WORKER)) {
                    return line.trim();
                }
            }
            SystemClock.sleep(20);
        }
        throw new AssertionError("The isolated worker process was not observed");
    }

    private static String shell(UiAutomation ui, String command) throws IOException {
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))) {
            var output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static AccessibilityNodeInfo accessibilityFocus(UiAutomation ui) {
        var root = ui.getRootInActiveWindow();
        return root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
    }

    private void gesture(String action, Rect position) {
        var request = new Bundle();
        request.putString(action, position.centerX() + "," + position.centerY());
        sendStatus(2, request);
    }

    private static AccessibilityNodeInfo waitFor(UiAutomation ui, Predicate<AccessibilityNodeInfo> match, long timeout) {
        long deadline = SystemClock.uptimeMillis() + timeout;
        while (SystemClock.uptimeMillis() < deadline) {
            var node = find(ui.getRootInActiveWindow(), match);
            if (node != null) return node;
            SystemClock.sleep(20);
        }
        throw new AssertionError("Expected accessibility node absent");
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, Predicate<AccessibilityNodeInfo> match) {
        if (node == null) return null;
        if (match.test(node)) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            var found = find(node.getChild(index), match);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean labelled(AccessibilityNodeInfo node, String label) {
        return node != null && PACKAGE.contentEquals(node.getPackageName())
            && (hasText(node.getText(), label) || hasText(node.getContentDescription(), label));
    }

    private static boolean hasText(CharSequence text, String label) {
        return text != null && text.toString().contains(label);
    }
}
