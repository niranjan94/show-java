package test.fixture.inspection;

import android.app.Activity;
import android.webkit.WebView;

public final class Launcher extends Activity {
    public static void enableDebugging() {
        WebView.setWebContentsDebuggingEnabled(true);
    }

    public static void disableDebugging() {
        WebView.setWebContentsDebuggingEnabled(false);
    }
}
