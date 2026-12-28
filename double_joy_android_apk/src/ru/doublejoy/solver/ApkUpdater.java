package ru.doublejoy.solver;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Проверка и установка обновления APK из публичных релизов GitHub (Slim-Sam/Double-joy).
 * Построено по референсу snowy_helper_apk/UpdateChecker.java:
 * - проверка canRequestPackageInstalls() на Android 8+ и открытие настроек при отказе;
 * - лимит размера (32 МБ), проверка PK-magic (zip), опциональная проверка размера/SHA-256;
 * - атомарная запись в cacheDir/doublejoy-update.apk и запуск системного установщика.
 */
public final class ApkUpdater {
    private static final String REPO = "Slim-Sam/Double-joy";
    private static final String LATEST_RELEASE_URL = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final int MAX_APK_BYTES = 32 * 1024 * 1024;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private ApkUpdater() {}

    public interface Callback {
        void progress(String text);
        void done(boolean ok, String text);
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    public static boolean start(Context ctx, Callback callback) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        final Context c = ctx.getApplicationContext();
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean ok = false;
            String text;
            try {
                text = run(c, h, callback);
                ok = true;
            } catch (NeedsInstallPermissionException e) {
                text = e.getMessage();
                ApkUpdaterStatus.emit(ApkUpdaterStatus.STATE_NEEDS_PERMISSION, text);
            } catch (Exception e) {
                text = "Обновление остановлено: " + (e.getMessage() == null ? "ошибка сети" : e.getMessage());
                ApkUpdaterStatus.emit(ApkUpdaterStatus.STATE_ERROR, text);
            } finally {
                RUNNING.set(false);
            }
            final boolean result = ok;
            final String message = text;
            h.post(() -> {
                if (callback != null) callback.done(result, message);
            });
        }, "doublejoy-update").start();
        return true;
    }

    private static final class NeedsInstallPermissionException extends Exception {
        NeedsInstallPermissionException(String message) {
            super(message);
        }
    }

    private static void emitProgress(Handler h, Callback cb, String state, String text) {
        ApkUpdaterStatus.emit(state, text);
        if (cb != null) {
            h.post(() -> cb.progress(text));
        }
    }

    private static String run(Context c, Handler h, Callback cb) throws Exception {
        emitProgress(h, cb, ApkUpdaterStatus.STATE_CHECKING, "Проверяю последнюю версию в GitHub Releases…");

        PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
        int currentCode = pi.versionCode;
        String currentName = pi.versionName == null ? "" : pi.versionName;

        JSONObject release = httpGetJson(LATEST_RELEASE_URL);
        String tagName = release.optString("tag_name", "").trim();
        String remoteVersion = stripLeadingV(tagName);
        if (remoteVersion.isEmpty()) {
            throw new Exception("не найден тег последнего релиза");
        }

        if (compareVersions(remoteVersion, currentName) <= 0) {
            String msg = "Установлена последняя версия (" + currentName + ", код " + currentCode + ").";
            ApkUpdaterStatus.emit(ApkUpdaterStatus.STATE_UP_TO_DATE, msg);
            return msg;
        }

        JSONObject apkAsset = findApkAsset(release.optJSONArray("assets"));
        if (apkAsset == null) {
            throw new Exception("в релизе " + tagName + " не найден файл .apk");
        }

        String downloadUrl = apkAsset.optString("browser_download_url", "");
        long expectedSize = apkAsset.optLong("size", 0L);
        String digestField = apkAsset.optString("digest", "");
        String expectedSha = digestField.startsWith("sha256:") ? digestField.substring(7).trim() : "";

        if (downloadUrl.isEmpty()) {
            throw new Exception("пустая ссылка на скачивание APK");
        }

        emitProgress(h, cb, ApkUpdaterStatus.STATE_DOWNLOADING,
                "Найдена версия " + remoteVersion + ". Скачиваю APK…");

        byte[] apk = downloadApkBytes(downloadUrl);
        if (apk.length < 1024) {
            throw new Exception("скачанный APK выглядит пустым (" + apk.length + " байт)");
        }
        if (apk[0] != 'P' || apk[1] != 'K') {
            throw new Exception("скачанный файл не является корректным APK (нет PK-заголовка)");
        }
        if (expectedSize > 0 && apk.length != expectedSize) {
            throw new Exception("скачанный APK не совпал по размеру (" + apk.length + " вместо " + expectedSize + ")");
        }
        if (!expectedSha.isEmpty() && !sha256Hex(apk).equalsIgnoreCase(expectedSha)) {
            throw new Exception("скачанный APK не совпал по SHA-256 — обновление остановлено");
        }

        File tmp = new File(c.getCacheDir(), ApkFileProvider.APK_FILENAME + ".tmp");
        File dest = new File(c.getCacheDir(), ApkFileProvider.APK_FILENAME);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(apk);
        }
        if (dest.exists() && !dest.delete()) {
            // Best-effort cleanup before renameTo
        }
        if (!tmp.renameTo(dest)) {
            throw new Exception("не удалось сохранить скачанный APK");
        }

        install(c);
        String doneMsg = "Скачана версия " + remoteVersion + ". Открываю установщик — подтверди установку.";
        ApkUpdaterStatus.emit(ApkUpdaterStatus.STATE_INSTALLING, doneMsg);
        return doneMsg;
    }

    private static void install(Context c) throws Exception {
        if (Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            throw new NeedsInstallPermissionException(
                    "Разреши этому приложению установку из неизвестных источников "
                            + "(нажми «⚙ Настройки установки»), затем нажми «Обновить» ещё раз"
            );
        }
        Uri uri = new Uri.Builder()
                .scheme("content")
                .authority(ApkFileProvider.AUTHORITY)
                .path("/update.apk")
                .build();
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        c.startActivity(i);
    }

    /** Открыть системную страницу разрешения установки для этого приложения. */
    public static void openInstallPermissionSettings(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            Intent i = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + c.getPackageName())
            );
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception e) {
            Toast.makeText(c, "Не удалось открыть настройки установки", Toast.LENGTH_LONG).show();
        }
    }

    private static JSONObject findApkAsset(JSONArray assets) {
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "").toLowerCase();
            if (name.endsWith(".apk")) return a;
        }
        return null;
    }

    private static JSONObject httpGetJson(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            conn.setRequestProperty("User-Agent", "double-joy-solver");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new Exception("GitHub API вернул HTTP " + code);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] downloadApkBytes(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(180000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "double-joy-solver");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new Exception("не удалось скачать APK (HTTP " + code + ")");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > MAX_APK_BYTES) {
                        throw new Exception("скачанный APK больше допустимого размера (32 МБ)");
                    }
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    private static String stripLeadingV(String v) {
        if (v == null) return "";
        String s = v.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1).trim();
        }
        return s;
    }

    private static int compareVersions(String a, String b) {
        String[] pa = stripLeadingV(a).split("\\.");
        String[] pb = stripLeadingV(b).split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int na = parsePart(i < pa.length ? pa[i] : "0");
            int nb = parsePart(i < pb.length ? pb[i] : "0");
            if (na != nb) return Integer.compare(na, nb);
        }
        return 0;
    }

    private static int parsePart(String p) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length(); i++) {
            char ch = p.charAt(i);
            if (ch >= '0' && ch <= '9') sb.append(ch);
            else break;
        }
        if (sb.length() == 0) return 0;
        try {
            return Integer.parseInt(sb.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte v : digest) {
            sb.append(String.format("%02x", v & 0xFF));
        }
        return sb.toString();
    }
}
