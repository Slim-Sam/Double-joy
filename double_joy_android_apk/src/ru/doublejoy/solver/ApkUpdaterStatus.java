package ru.doublejoy.solver;

import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import org.json.JSONObject;

/**
 * Хранит последнее состояние обновления APK и пушит его в WebView через
 * window.NativeBridge.apkUpdateStatus(state, message).
 */
public final class ApkUpdaterStatus {
    public static final String STATE_IDLE = "idle";
    public static final String STATE_CHECKING = "checking";
    public static final String STATE_DOWNLOADING = "downloading";
    public static final String STATE_INSTALLING = "installing";
    public static final String STATE_UP_TO_DATE = "up_to_date";
    public static final String STATE_NEEDS_PERMISSION = "needs_permission";
    public static final String STATE_ERROR = "error";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile WebView sWebView;
    private static volatile String sLastState = STATE_IDLE;
    private static volatile String sLastMessage = "";

    private ApkUpdaterStatus() {}

    public static void attachWebView(WebView webView) {
        sWebView = webView;
    }

    public static void detachWebView(WebView webView) {
        if (sWebView == webView) {
            sWebView = null;
        }
    }

    public static String getLastState() {
        return sLastState;
    }

    public static String getLastMessage() {
        return sLastMessage;
    }

    public static void emit(final String state, final String message) {
        sLastState = state == null ? STATE_IDLE : state;
        sLastMessage = message == null ? "" : message;
        MAIN.post(() -> {
            WebView wv = sWebView;
            if (wv == null) return;
            String jsState = JSONObject.quote(sLastState);
            String jsMsg = JSONObject.quote(sLastMessage);
            wv.evaluateJavascript(
                    "window.NativeBridge && window.NativeBridge.apkUpdateStatus && window.NativeBridge.apkUpdateStatus("
                            + jsState + ", " + jsMsg + ");",
                    null
            );
        });
    }
}
