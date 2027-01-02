package ru.doublejoy.solver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Non-Overlapping Variant 4 ("Combo") Floating Overlay + MediaProjection Service (Android 8..15).
 *
 * Architecture:
 * 1) arTargetsView (FLAG_NOT_TOUCHABLE): 100% touch-through AR target circles 1-2-3 directly over
 *    calibrated target hex cells on the real game board + amber !#cid hex rings on diff cells.
 * 2) rootContainer (Top Dock): Ultra-compact 2-row control header strictly above cell #15, with:
 *    - [↻ Обнов.] 1-tap recalibration & snap-back of AR circles and panels;
 *    - [AR ⇄] 1-tap switcher (Combo: AR + Bottom Strip / AR Only / Top Dock Only);
 *    - [Поле ▼/▲] collapsible interactive 20-cell solver board with tap-to-inspect stack layers;
 *    - [? Сверить] collapsible approval-gated board diff drawer (works solo or side-by-side with Поле!).
 * 3) bottomStripContainer: Draggable horizontal 3-stack strip positioned in the empty valley
 *    between hex board bottom and 3 hand stacks, showing FULL stack layer contents (chip icons + counts
 *    + bottom->top▲ text) and [А ⇄ Б] card order toggle (Default А: fixed over own physical stack).
 */
public final class CaptureOverlayService extends Service {

    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String ACTION_STOP = "ru.doublejoy.solver.STOP_OVERLAY";

    private static final String CHANNEL_ID = "double_joy_capture_channel";
    private static final String PREFS_NAME = "doublejoy_overlay_prefs";
    private static final String PREF_DISPLAY_MODE = "display_mode";
    private static final String PREF_SORT_BY_STEP = "strip_sort_by_step";
    private static final int NOTIF_ID = 1007;

    private static volatile CaptureOverlayService sActiveService;

    public static boolean isRunning() {
        return sActiveService != null;
    }

    public static void notifyWebStateUpdated() {
        final CaptureOverlayService svc = sActiveService;
        if (svc != null) {
            svc.mainHandler.post(svc::refreshOverlayUi);
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** Цикл опроса ответа внешнего анализа (analysis/resp_<id>.json). */
    private final Handler analysisHandler = new Handler(Looper.getMainLooper());
    private final Runnable analysisPollRunnable = new Runnable() {
        @Override public void run() { pollAnalysisResponse(); }
    };
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** Аудит v2: подача задачи в worker с guard'ом — при остановленном/переполненном исполнителе одна строка в лог, поток не падает. */
    private void runOnWorkerSafe(String task, Runnable r) {
        try {
            worker.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException rej) {
            AppState st0 = AppState.get();
            if (st0 != null) {
                st0.enqueueLogEvent("save", "РАБОТ", "worker остановлен — задача «" + task + "» пропущена", null, false);
            }
        }
    }

    private WindowManager windowManager;
    private int realScreenW = 1080;
    private int realScreenH = 2400;

    // 1. Pass-through full-screen AR canvas (FLAG_NOT_TOUCHABLE)
    private ArTargetsCanvasView arTargetsView;
    private WindowManager.LayoutParams arParams;

    // 2. Top compact header + collapsible Поле / Сверить drawers
    private FrameLayout rootContainer;
    private WindowManager.LayoutParams topParams;
    private LinearLayout expandedCard;
    private ImageView collapsedBubble;
    private boolean isCollapsed = false;
    private boolean isBoardDrawerOpen = false;
    private boolean userMovedTop = false;

    // 3. Bottom horizontal 3-stack strip in the gap between hex board and hand tray
    private LinearLayout bottomStripContainer;
    private WindowManager.LayoutParams bottomParams;
    private boolean userMovedBottom = false;

    // Header UI widgets
    private TextView lblStage;
    private TextView lblScore;
    private Button btnRecalibrate;
    private Button btnArMode;
    private Button btnToggleBoard;
    private Button btnCheckBoard;
    private Button btnLevelSession;
    private TextView lblCompactBanner;
    private LinearLayout modeAdviceRow;
    private TextView lblModeAdvice;
    private Button btnApplyModeAdvice;
    private Button btnDismissModeAdvice;
    private LinearLayout topDockedStripHolder;
    private LinearLayout drawerContainer;

    // MediaProjection state
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private int capWidth;
    private int capHeight;
    private int screenDensity;
    private boolean isBusyScanning = false;

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            mainHandler.post(() -> {
                releaseCaptureResources();
                stopSelf();
            });
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    @SuppressWarnings("deprecation")
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        sActiveService = this;
        AppState st = AppState.get();
        st.lastPlan = null; // G4(а): старт сервиса — старые метки (кольца) не переживают сессию
        clearMarkerSnap("start");
        st.ensureInitialized(getApplicationContext());
        loadOverlayPrefs(st);
        updateScreenMetrics();
        ensureDefaultGeometry();

        startForegroundWithProjectionType();
        boolean vpnGranted = (intent != null) && intent.getBooleanExtra("EXTRA_VPN_GRANTED", false);
        startTrafficCaptureOnce(vpnGranted);

        if (intent != null && intent.hasExtra(EXTRA_RESULT_CODE)) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (resultData != null) {
                setupMediaProjection(resultCode, resultData);
            }
        }

        if (rootContainer == null && Settings.canDrawOverlays(this)) {
            createFloatingOverlayWindows();
        }
        // 🧠 Восстановление канала анализа: если перезапуск оверлея произошёл,
        // когда запрос уже ушёл, но опрос ответа не шёл — перезапускаем цикл опроса.
        // Без этого pending-флаг застывает, и новые запросы блокируются «Анализ ещё идёт».
        if (AnalysisChannel.isPending()) {
            analysisHandler.removeCallbacks(analysisPollRunnable);
            analysisHandler.postDelayed(analysisPollRunnable, AnalysisChannel.pollIntervalMs());
        }
        refreshOverlayUi();
        return START_STICKY;
    }

    private void loadOverlayPrefs(AppState st) {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            st.overlayDisplayMode = sp.getInt(PREF_DISPLAY_MODE, 0) % 3;
            st.overlayStripSortByStep = sp.getBoolean(PREF_SORT_BY_STEP, false);
        } catch (Exception ignored) {}
    }

    private void saveOverlayPrefs(AppState st) {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_DISPLAY_MODE, st.overlayDisplayMode)
                    .putBoolean(PREF_SORT_BY_STEP, st.overlayStripSortByStep)
                    .apply();
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void updateScreenMetrics() {
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (windowManager != null) {
            DisplayMetrics dm = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(dm);
            realScreenW = Math.max(360, dm.widthPixels);
            realScreenH = Math.max(640, dm.heightPixels);
            screenDensity = dm.densityDpi;
        }
    }

    private static final String GEO_CACHE_PREFS = "screen_geo_cache";

    private String geoCacheKey(int stageNo, int rotationDeg, int w, int h) {
        return "geo_" + stageNo + "_" + rotationDeg + "_" + w + "_" + h;
    }

    private void saveCalibratedGeo(SolverEngine.ScreenBoardGeometry geo, int w, int h) {
        if (geo == null || !geo.calibratedFromScreen || geo.stageNo < 1 || w <= 0 || h <= 0) return;
        try {
            JSONObject jo = new JSONObject();
            jo.put("stageNo", geo.stageNo);
            jo.put("rotationDeg", geo.rotationDeg);
            jo.put("paneLeftNorm", geo.paneLeftNorm);
            jo.put("paneWidthNorm", geo.paneWidthNorm);
            jo.put("gameTopNormY", geo.gameTopNormY);
            jo.put("centerXNorm", geo.centerXNorm);
            jo.put("centerYNorm", geo.centerYNorm);
            jo.put("scaleXNorm", geo.scaleXNorm);
            jo.put("scaleYNorm", geo.scaleYNorm);
            jo.put("boardTopNormY", geo.boardTopNormY);
            jo.put("boardBotNormY", geo.boardBotNormY);
            jo.put("handTopNormY", geo.handTopNormY);
            jo.put("midWorldX", geo.midWorldX);
            jo.put("midWorldY", geo.midWorldY);
            jo.put("calibratedFromScreen", true);
            getSharedPreferences(GEO_CACHE_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(geoCacheKey(geo.stageNo, geo.rotationDeg, w, h), jo.toString())
                    .apply();
        } catch (Throwable ignored) {}
    }

    private SolverEngine.ScreenBoardGeometry loadCalibratedGeo(int stageNo, int rotationDeg, int w, int h) {
        if (stageNo < 1 || w <= 0 || h <= 0) return null;
        try {
            String raw = getSharedPreferences(GEO_CACHE_PREFS, Context.MODE_PRIVATE)
                    .getString(geoCacheKey(stageNo, rotationDeg, w, h), null);
            if (raw == null || raw.isEmpty()) return null;
            JSONObject jo = new JSONObject(raw);
            if (!jo.optBoolean("calibratedFromScreen", false)) return null;
            SolverEngine.ScreenBoardGeometry g = new SolverEngine.ScreenBoardGeometry();
            g.stageNo = jo.getInt("stageNo");
            g.rotationDeg = jo.getInt("rotationDeg");
            g.paneLeftNorm = jo.getDouble("paneLeftNorm");
            g.paneWidthNorm = jo.getDouble("paneWidthNorm");
            g.gameTopNormY = jo.getDouble("gameTopNormY");
            g.centerXNorm = jo.getDouble("centerXNorm");
            g.centerYNorm = jo.getDouble("centerYNorm");
            g.scaleXNorm = jo.getDouble("scaleXNorm");
            g.scaleYNorm = jo.getDouble("scaleYNorm");
            g.boardTopNormY = jo.getDouble("boardTopNormY");
            g.boardBotNormY = jo.getDouble("boardBotNormY");
            g.handTopNormY = jo.getDouble("handTopNormY");
            g.midWorldX = jo.getDouble("midWorldX");
            g.midWorldY = jo.getDouble("midWorldY");
            g.calibratedFromScreen = true;
            return g;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void ensureDefaultGeometry() {
        AppState st = AppState.get();
        if (st.screenGeo == null || st.screenGeo.stageNo != st.stageNo || st.screenGeo.rotationDeg != st.rotationDeg) {
            SolverEngine.ScreenBoardGeometry cached = loadCalibratedGeo(st.stageNo, st.rotationDeg, realScreenW, realScreenH);
            if (cached != null) {
                st.screenGeo = cached;
                st.geoScreenW = realScreenW;
                st.geoScreenH = realScreenH;
                st.enqueueLogEvent("save", "\u0422\u0420\u0410\u0424\u0418\u041a",
                        "GEO from cache: stage=" + st.stageNo + " rot=" + st.rotationDeg
                                + " " + realScreenW + "x" + realScreenH + " calibrated=true",
                        null, false);
                return;
            }
            Map<Integer, SolverEngine.StageCfg> stages = SolverEngine.getStages(getApplicationContext());
            SolverEngine.StageCfg stg = stages.get(st.stageNo);
            SolverEngine.ScreenBoardGeometry prevGeo = st.screenGeo;
            st.screenGeo = SolverEngine.createDefaultScreenGeometry(stg, st.rotationDeg, realScreenW, realScreenH);
            // 1.0.66 (п.2): подмена калиброванной геометрии default при активной сессии — одна строка; маркеры на паузе до detect
            if (prevGeo != null && prevGeo.calibratedFromScreen && st.sessionActive) {
                st.enqueueLogEvent("save", "ТРАФИК", "GEO подмена: калиброванная геометрия заменена default (stage "
                        + prevGeo.stageNo + "→" + st.stageNo + ", rot " + prevGeo.rotationDeg + "→" + st.rotationDeg
                        + ") — маркеры на паузе до detect", null, false);
            }
        }
    }

    private void startForegroundWithProjectionType() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Автозахват «Двойная радость»",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Плавающая панель захвата экрана и AR-подсказки ходов");
            nm.createNotificationChannel(ch);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent piOpen = PendingIntent.getActivity(this, 1, openIntent, piFlags);

        Intent stopIntent = new Intent(this, CaptureOverlayService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent piStop = PendingIntent.getService(this, 2, stopIntent, piFlags);

        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        Notification notif = nb
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Решалка «Двойная радость» активна")
                .setContentText("Неперекрывающий AR-оверлей готов к сканированию")
                .setContentIntent(piOpen)
                .addAction(new Notification.Action.Builder(R.drawable.ic_launcher, "Закрыть", piStop).build())
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    @SuppressWarnings("deprecation")
    private void setupMediaProjection(int resultCode, Intent resultData) {
        releaseCaptureResources();
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) return;
            mediaProjection = mpm.getMediaProjection(resultCode, resultData);
            if (mediaProjection == null) return;

            mediaProjection.registerCallback(projectionCallback, mainHandler);
            updateScreenMetrics();

            double scale = realScreenW > 720 ? (720.0 / realScreenW) : 1.0;
            capWidth = Math.max(360, ((int) Math.round(realScreenW * scale) / 2) * 2);
            capHeight = Math.max(640, ((int) Math.round(realScreenH * scale) / 2) * 2);

            imageReader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 2);
            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "DoubleJoyScreenCap",
                    capWidth,
                    capHeight,
                    screenDensity,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(),
                    null,
                    mainHandler
            );
        } catch (Exception e) {
            e.printStackTrace();
            Toast.makeText(this, "Ошибка инициализации захвата: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private float ovScale() {
        float density = Math.max(1.0f, getResources().getDisplayMetrics().density);
        SolverEngine.ScreenBoardGeometry geo = AppState.get().screenGeo;
        int paneW = (geo != null && geo.paneWidthNorm > 0.25)
                ? (int) Math.round(geo.paneWidthNorm * realScreenW)
                : realScreenW;
        float paneDp = paneW / density;
        return Math.max(0.82f, Math.min(1.14f, paneDp / 360.0f));
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private int sdp(float v) {
        return dp(v * ovScale());
    }

    private void setScaledTextDp(TextView tv, float sizeDp) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp * ovScale());
    }

    private GradientDrawable roundedBg(int fillArgb, int strokeArgb, float strokeDp, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillArgb);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) gd.setStroke(Math.max(1, dp(strokeDp)), strokeArgb);
        return gd;
    }

    private Button makeSmallBtn(String text, int bgArgb, int strokeArgb, float textSp, int padHdp, int padVdp) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        setScaledTextDp(b, textSp);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(sdp(padHdp), sdp(padVdp), sdp(padHdp), sdp(padVdp));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setBackground(roundedBg(bgArgb, strokeArgb, 1.1f, 7f));
        return b;
    }

    private void applyCutoutShortEdges(WindowManager.LayoutParams lp) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
    }

    private int computePaneCenterX(int viewWidthPx) {
        SolverEngine.ScreenBoardGeometry geo = AppState.get().screenGeo;
        double paneCenterNorm = (geo != null) ? (geo.paneLeftNorm + 0.5 * geo.paneWidthNorm) : 0.5;
        int targetLeft = (int) Math.round(paneCenterNorm * realScreenW - viewWidthPx * 0.5);
        return Math.max(dp(4), Math.min(realScreenW - viewWidthPx - dp(4), targetLeft));
    }

    private int computeIdealTopDockY() {
        SolverEngine.ScreenBoardGeometry geo = AppState.get().screenGeo;
        int safeTop = dp(24);
        if (geo != null && geo.calibratedFromScreen) {
            int gameTopPx = (int) Math.round(geo.gameTopNormY * realScreenH);
            int boardTopPx = (int) Math.round(geo.boardTopNormY * realScreenH);
            int maxAllowedTop = Math.max(dp(4), boardTopPx - sdp(82));
            return Math.min(maxAllowedTop, Math.max(safeTop, gameTopPx + dp(4)));
        }
        return safeTop;
    }

    private int computeIdealBottomStripY() {
        SolverEngine.ScreenBoardGeometry geo = AppState.get().screenGeo;
        int stripMeasuredH = (bottomStripContainer != null && bottomStripContainer.getHeight() > dp(32))
                ? bottomStripContainer.getHeight()
                : sdp(72);
        if (geo != null) {
            int boardBotPx = (int) Math.round(geo.boardBotNormY * realScreenH);
            int handTopPx = (int) Math.round(geo.handTopNormY * realScreenH);
            // Strictly anchor bottom edge ABOVE handTopPx so strip NEVER drops onto hand stacks or boosters!
            int maxAllowedY = handTopPx - stripMeasuredH - sdp(3);
            int gapMidY = (boardBotPx + handTopPx) / 2 - stripMeasuredH / 2;
            int y = Math.min(maxAllowedY, gapMidY);
            return Math.max(dp(110), Math.min(realScreenH - dp(150), y));
        }
        return (int) Math.round(realScreenH * 0.618);
    }

    private int computePanelWidthPx() {
        SolverEngine.ScreenBoardGeometry geo = AppState.get().screenGeo;
        int paneW = (geo != null && geo.paneWidthNorm > 0.25)
                ? (int) Math.round(geo.paneWidthNorm * realScreenW)
                : realScreenW;
        return Math.max(dp(260), Math.min(paneW - dp(8), dp(432)));
    }

    @SuppressWarnings("deprecation")
    private void createFloatingOverlayWindows() {
        updateScreenMetrics();
        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        // ------------------------------------------------------------------
        // WINDOW 1: Pass-through Full-Screen AR Targets Layer (FLAG_NOT_TOUCHABLE)
        // ------------------------------------------------------------------
        arParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        arParams.gravity = Gravity.TOP | Gravity.START;
        applyCutoutShortEdges(arParams);
        arTargetsView = new ArTargetsCanvasView(this);
        windowManager.addView(arTargetsView, arParams);

        // ------------------------------------------------------------------
        // WINDOW 2: Bottom Horizontal 3-Stack Strip (in board-to-hand valley)
        // ------------------------------------------------------------------
        int panelW = computePanelWidthPx();
        bottomParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        bottomParams.gravity = Gravity.TOP | Gravity.START;
        bottomParams.x = computePaneCenterX(panelW);
        bottomParams.y = computeIdealBottomStripY();
        applyCutoutShortEdges(bottomParams);

        bottomStripContainer = new LinearLayout(this);
        bottomStripContainer.setOrientation(LinearLayout.VERTICAL);
        bottomStripContainer.setPadding(dp(5), dp(4), dp(5), dp(5));
        bottomStripContainer.setBackground(roundedBg(0xEE0B1324, 0xFF475569, 1.3f, 11f));
        windowManager.addView(bottomStripContainer, bottomParams);

        // ------------------------------------------------------------------
        // WINDOW 3: Top Compact Header + Collapsible Поле / Сверить Drawers
        // ------------------------------------------------------------------
        topParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        topParams.gravity = Gravity.TOP | Gravity.START;
        topParams.x = computePaneCenterX(panelW);
        topParams.y = computeIdealTopDockY();
        applyCutoutShortEdges(topParams);

        rootContainer = new FrameLayout(this);

        // Collapsed [SUD] Suicide Squad crest badge
        collapsedBubble = new ImageView(this);
        collapsedBubble.setImageResource(R.drawable.sud_crest);
        collapsedBubble.setScaleType(ImageView.ScaleType.FIT_CENTER);
        collapsedBubble.setPadding(sdp(4), sdp(4), sdp(4), sdp(4));
        collapsedBubble.setBackground(roundedBg(0xF20B1324, 0xFFD97706, 2f, 24f));
        collapsedBubble.setVisibility(View.GONE);
        FrameLayout.LayoutParams bubbleLp = new FrameLayout.LayoutParams(sdp(48), sdp(48));
        rootContainer.addView(collapsedBubble, bubbleLp);

        // Expanded compact top card
        expandedCard = new LinearLayout(this);
        expandedCard.setOrientation(LinearLayout.VERTICAL);
        expandedCard.setPadding(sdp(6), sdp(5), sdp(6), sdp(6));
        expandedCard.setBackground(roundedBg(0xEE0B1324, 0xFF475569, 1.4f, 12f));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(panelW, FrameLayout.LayoutParams.WRAP_CONTENT);
        rootContainer.addView(expandedCard, cardLp);

        // --- Row 1: Stage, Score, [↻ Обнов.], [AR ⇄], [Поле ▼], [↗], [−], [✕] ---
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        Button btnPrevStage = makeSmallBtn("‹", 0xFF171F30, 0xFF64748B, 12.0f, 5, 2);
        lblStage = new TextView(this);
        lblStage.setTextColor(0xFFF8FAFC);
        setScaledTextDp(lblStage, 10.6f);
        lblStage.setTypeface(Typeface.DEFAULT_BOLD);
        lblStage.setPadding(sdp(2), 0, sdp(2), 0);
        Button btnNextStage = makeSmallBtn("›", 0xFF171F30, 0xFF64748B, 12.0f, 5, 2);

        lblScore = new TextView(this);
        lblScore.setTextColor(0xFFFDE047);
        setScaledTextDp(lblScore, 10.2f);
        lblScore.setTypeface(Typeface.DEFAULT_BOLD);
        lblScore.setSingleLine(true);
        lblScore.setEllipsize(TextUtils.TruncateAt.END);
        lblScore.setPadding(sdp(3), 0, sdp(2), 0);
        LinearLayout.LayoutParams scoreLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lblScore.setLayoutParams(scoreLp);

        btnRecalibrate = makeSmallBtn("↻ Обн.", 0xFF0F2A44, 0xFF38BDF8, 9.5f, 4, 3);
        btnArMode = makeSmallBtn("AR ⇄", 0xFF064E3B, 0xFF34D399, 9.5f, 4, 3);
        btnToggleBoard = makeSmallBtn("Поле ▼", 0xFF171F30, 0xFF64748B, 9.5f, 4, 3);
        Button btnOpenApp = makeSmallBtn("↗", 0xFF1E3A8A, 0xFF60A5FA, 10.6f, 4, 2);
        Button btnCollapse = makeSmallBtn("−", 0xFF334155, 0xFF94A3B8, 11.2f, 4, 2);
        Button btnClose = makeSmallBtn("✕", 0xFF7F1D1D, 0xFFF87171, 10.4f, 4, 2);

        addWithLeftGap(headerRow, btnPrevStage, 0);
        addWithLeftGap(headerRow, lblStage, 0);
        addWithLeftGap(headerRow, btnNextStage, 0);
        headerRow.addView(lblScore);
        addWithLeftGap(headerRow, btnRecalibrate, 2);
        addWithLeftGap(headerRow, btnArMode, 2);
        addWithLeftGap(headerRow, btnToggleBoard, 2);
        addWithLeftGap(headerRow, btnOpenApp, 2);
        addWithLeftGap(headerRow, btnCollapse, 2);
        addWithLeftGap(headerRow, btnClose, 2);
        expandedCard.addView(headerRow);

        // --- Row 2: [✋ Рука] [⏩ Шаг+Рука] [? Сверить] ---
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = sdp(4);
        actionsRow.setLayoutParams(arLp);

        Button btnScanHandOnly = makeSmallBtn("✋ Рука", 0xFF0284C7, 0xFF7DD3FC, 10.8f, 5, 4);
        Button btnStepAndHand = makeSmallBtn("⏩ Шаг+Рука", 0xFF059669, 0xFF6EE7B7, 10.8f, 5, 4);
        btnScanHandOnly.setVisibility(View.GONE);
        btnStepAndHand.setVisibility(View.GONE);
        btnLevelSession = makeSmallBtn("▶ Начать", 0xFF7C2D12, 0xFFFDBA74, 10.8f, 5, 4);
        btnCheckBoard = makeSmallBtn("? Сверить", 0xFF7C2D12, 0xFFFDBA74, 10.8f, 5, 4);

        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.90f);
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.24f);
        b2Lp.leftMargin = sdp(4);
        LinearLayout.LayoutParams b3Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        b3Lp.leftMargin = 0;

        actionsRow.addView(btnLevelSession, b1Lp);
        actionsRow.addView(btnStepAndHand, b2Lp);
        actionsRow.addView(btnCheckBoard, b3Lp);
        expandedCard.addView(actionsRow);



        // --- Compact Status / Reroll Warning Banner (shown only when needed so header stays slim!) ---
        lblCompactBanner = new TextView(this);
        lblCompactBanner.setTextColor(0xFFE2E8F0);
        setScaledTextDp(lblCompactBanner, 9.8f);
        lblCompactBanner.setTypeface(Typeface.DEFAULT_BOLD);
        lblCompactBanner.setPadding(sdp(6), sdp(3), sdp(6), sdp(3));
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = sdp(4);
        lblCompactBanner.setLayoutParams(cbLp);
        lblCompactBanner.setVisibility(View.GONE);
        expandedCard.addView(lblCompactBanner);

        // --- Smart Stage & Pre-Deadlock Solver Mode Advisor Row ---
        modeAdviceRow = new LinearLayout(this);
        modeAdviceRow.setOrientation(LinearLayout.HORIZONTAL);
        modeAdviceRow.setGravity(Gravity.CENTER_VERTICAL);
        modeAdviceRow.setPadding(sdp(5), sdp(3), sdp(4), sdp(3));
        LinearLayout.LayoutParams maRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        maRowLp.topMargin = sdp(4);
        modeAdviceRow.setLayoutParams(maRowLp);
        modeAdviceRow.setVisibility(View.GONE);

        lblModeAdvice = new TextView(this);
        lblModeAdvice.setTextColor(0xFFFEF3C7);
        setScaledTextDp(lblModeAdvice, 8.9f);
        lblModeAdvice.setTypeface(Typeface.DEFAULT_BOLD);
        lblModeAdvice.setMaxLines(2);
        lblModeAdvice.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams maTxtLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        maTxtLp.rightMargin = sdp(4);
        modeAdviceRow.addView(lblModeAdvice, maTxtLp);

        btnApplyModeAdvice = makeSmallBtn("Вкл.", 0xFF059669, 0xFF6EE7B7, 8.9f, 5, 3);
        modeAdviceRow.addView(btnApplyModeAdvice);

        btnDismissModeAdvice = makeSmallBtn("✕", 0xFF334155, 0xFF94A3B8, 8.8f, 4, 3);
        LinearLayout.LayoutParams maDisLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        maDisLp.leftMargin = sdp(3);
        modeAdviceRow.addView(btnDismissModeAdvice, maDisLp);
        expandedCard.addView(modeAdviceRow);

        // --- Optional Top-Docked 3-Stack Strip holder (used only in Mode 2: "Верхний док") ---
        topDockedStripHolder = new LinearLayout(this);
        topDockedStripHolder.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tdLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tdLp.topMargin = sdp(4);
        topDockedStripHolder.setLayoutParams(tdLp);
        topDockedStripHolder.setVisibility(View.GONE);
        expandedCard.addView(topDockedStripHolder);

        // --- Collapsible Drawers Container: [Поле ▲] and/or [? Сверить ▲] ---
        drawerContainer = new LinearLayout(this);
        drawerContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams dcLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dcLp.topMargin = dp(5);
        drawerContainer.setLayoutParams(dcLp);
        drawerContainer.setVisibility(View.GONE);
        expandedCard.addView(drawerContainer);

        // Drag listeners
        attachWindowDragListener(headerRow, rootContainer, topParams, false, true);
        attachWindowDragListener(collapsedBubble, rootContainer, topParams, true, true);

        // Button handlers
        btnPrevStage.setOnClickListener(v -> {
            AppState.get().changeStage(getApplicationContext(), AppState.get().stageNo - 1);
            ensureDefaultGeometry();
            snapWindowsToIdealPositions();
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
        });
        btnNextStage.setOnClickListener(v -> {
            AppState.get().changeStage(getApplicationContext(), AppState.get().stageNo + 1);
            ensureDefaultGeometry();
            snapWindowsToIdealPositions();
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
        });
        btnRecalibrate.setOnClickListener(v -> triggerRecalibrateAndSnap());
        btnArMode.setOnClickListener(v -> {
            AppState st = AppState.get();
            st.overlayDisplayMode = (st.overlayDisplayMode + 1) % 3;
            saveOverlayPrefs(st);
            String modeMsg = st.overlayDisplayMode == 0
                    ? "Режим Комбо: AR-кружки + нижняя полоска"
                    : (st.overlayDisplayMode == 1 ? "Режим: Только AR-кружки на поле" : "Режим: Единый верхний док");
            Toast.makeText(this, modeMsg, Toast.LENGTH_SHORT).show();
            refreshOverlayUi();
        });
        btnToggleBoard.setOnClickListener(v -> {
            isBoardDrawerOpen = !isBoardDrawerOpen;
            refreshOverlayUi();
        });
        btnOpenApp.setOnClickListener(v -> openMainApp());
        btnCollapse.setOnClickListener(v -> {
            isCollapsed = true;
            refreshOverlayUi();
        });
        btnClose.setOnClickListener(v -> {
            stopTrafficCapture();
            stopSelf();
        });

        btnScanHandOnly.setOnClickListener(v -> triggerScreenScan(false));
        btnStepAndHand.setOnClickListener(v -> triggerScreenScan(true));
        btnLevelSession.setOnClickListener(v -> onLevelSessionClicked());
        btnCheckBoard.setOnClickListener(v -> {
            if (AppState.get().pendingDiffResult != null) {
                // Toggle close if already open!
                AppState.get().discardPendingDiffs();
                refreshOverlayUi();
                MainActivity.notifyNativeStateUpdated();
            } else {
                triggerBoardDiffScan(false);
            }
        });

        windowManager.addView(rootContainer, topParams);
    }

    private void addWithLeftGap(LinearLayout parent, View child, int leftDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (leftDp > 0) lp.leftMargin = sdp(leftDp);
        parent.addView(child, lp);
    }

    private void openMainApp() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    private void attachWindowDragListener(
            View handle,
            final View windowRoot,
            final WindowManager.LayoutParams params,
            final boolean expandOnTap,
            final boolean isTopWindow
    ) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = params.x;
                        startY = params.y;
                        touchX = ev.getRawX();
                        touchY = ev.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = Math.round(ev.getRawX() - touchX);
                        int dy = Math.round(ev.getRawY() - touchY);
                        if (Math.abs(dx) > dp(4) || Math.abs(dy) > dp(4)) moved = true;
                        if (moved) {
                            params.x = Math.max(0, Math.min(realScreenW - dp(48), startX + dx));
                            params.y = Math.max(0, Math.min(realScreenH - dp(44), startY + dy));
                            if (isTopWindow) userMovedTop = true;
                            else userMovedBottom = true;
                            if (windowRoot != null && windowManager != null) {
                                try { windowManager.updateViewLayout(windowRoot, params); } catch (Exception ignored) {}
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved && expandOnTap) {
                            isCollapsed = false;
                            refreshOverlayUi();
                        }
                        return true;
                }
                return false;
            }
        });
    }

    private void setAllOverlaysCaptureHidden(boolean hidden) {
        int vis = hidden ? View.INVISIBLE : View.VISIBLE;
        if (arTargetsView != null) arTargetsView.setVisibility(hidden ? View.INVISIBLE : arTargetsView.desiredVisibility);
        if (rootContainer != null) rootContainer.setVisibility(vis);
        if (bottomStripContainer != null) {
            bottomStripContainer.setVisibility(hidden ? View.INVISIBLE : bottomStripDesiredVisibility());
        }
    }

    private int bottomStripDesiredVisibility() {
        AppState st = AppState.get();
        return (!isCollapsed && st.overlayDisplayMode == 0) ? View.VISIBLE : View.GONE;
    }

    private void snapWindowsToIdealPositions() {
        updateScreenMetrics();
        int panelW = computePanelWidthPx();
        userMovedTop = false;
        userMovedBottom = false;
        if (expandedCard != null) {
            FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) expandedCard.getLayoutParams();
            if (clp != null && clp.width != panelW) {
                clp.width = panelW;
                expandedCard.setLayoutParams(clp);
            }
        }
        if (topParams != null && rootContainer != null && windowManager != null) {
            topParams.x = computePaneCenterX(panelW);
            topParams.y = computeIdealTopDockY();
            try { windowManager.updateViewLayout(rootContainer, topParams); } catch (Exception ignored) {}
        }
        if (bottomParams != null && bottomStripContainer != null && windowManager != null) {
            bottomParams.x = computePaneCenterX(panelW);
            bottomParams.y = computeIdealBottomStripY();
            try { windowManager.updateViewLayout(bottomStripContainer, bottomParams); } catch (Exception ignored) {}
        }
    }

    private interface DualFrameCallback {
        void onDualCaptured(Bitmap uiBmp, Bitmap cleanBmp);
    }

    /**
     * Captures TWO screenshots per logged action:
     * 1) uiBmp — BEFORE hiding our floating app overlay (so log review shows exact live UI state);
     * 2) cleanBmp — AFTER hiding our floating app overlay (clean game frame for CV analysis & log).
     */
    private void captureUiThenCleanFrame(final int cleanDelayMs, final DualFrameCallback cb) {
        Bitmap firstTryUi = acquireCurrentScreenBitmap();
        if (firstTryUi != null) {
            proceedToCleanGrab(firstTryUi, cleanDelayMs, cb);
            return;
        }
        // Force a 1-frame SurfaceFlinger composite while our overlay is STILL visible
        if (rootContainer != null) rootContainer.invalidate();
        if (bottomStripContainer != null) bottomStripContainer.invalidate();
        mainHandler.postDelayed(() -> {
            Bitmap retryUi = acquireCurrentScreenBitmap();
            proceedToCleanGrab(retryUi, cleanDelayMs, cb);
        }, 38);
    }

    /** 1.0.69 (D69-1): дедлайн ожидания кадра, снятого ПОСЛЕ скрытия оверлея. */
    private static final long CLEAN_FRAME_DEADLINE_MS = 1000L;

    private void proceedToCleanGrab(final Bitmap uiBmp, final int cleanDelayMs, final DualFrameCallback cb) {
        setAllOverlaysCaptureHidden(true);
        // 1.0.69 (D69-1) + 1.0.91: дренируем очередь ImageReader, но ПОСЛЕДНИЙ кадр сохраняем в fallbackBmp
        // на случай статичного экрана (когда новый кадр не придёт за CLEAN_FRAME_DEADLINE_MS).
        int[] drainedCount = new int[1];
        final Bitmap fallbackBmp = drainImageReaderKeepLast(drainedCount);
        final int drained = drainedCount[0];
        final long drainT = android.os.SystemClock.uptimeMillis();
        // cleanDelayMs — только нижняя граница перед первой попыткой; гарантию даёт кадр, поставленный после дренажа
        mainHandler.postDelayed(() -> pollCleanFrame(uiBmp, fallbackBmp, cb, drained, drainT), cleanDelayMs);
    }

    /** 1.0.91: закрыть старые кадры в очереди ImageReader, но вернуть последний как запасной Bitmap. */
    private Bitmap drainImageReaderKeepLast(int[] outCount) {
        int n = 0;
        Image lastIm = null;
        Bitmap last = null;
        if (imageReader == null) {
            if (outCount != null && outCount.length > 0) outCount[0] = 0;
            return null;
        }
        try {
            while (n < 16) {
                Image im = imageReader.acquireNextImage();
                if (im == null) break;
                if (lastIm != null) {
                    try { lastIm.close(); } catch (Exception ignored) {}
                }
                lastIm = im;
                n++;
            }
            if (lastIm != null) {
                last = imageToBitmap(lastIm);
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            if (lastIm != null) {
                try { lastIm.close(); } catch (Exception ignored) {}
            }
        }
        if (outCount != null && outCount.length > 0) outCount[0] = n;
        return last;
    }

    /** 1.0.91: безопасное копирование Image -> Bitmap (Image закрывает вызывающий). */
    private Bitmap imageToBitmap(Image image) {
        if (image == null) return null;
        try {
            int width = image.getWidth();
            int height = image.getHeight();
            Image.Plane[] planes = image.getPlanes();
            ByteBuffer buffer = planes[0].getBuffer();
            buffer.rewind();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * width;
            Bitmap padded = Bitmap.createBitmap(
                    width + Math.max(0, rowPadding / pixelStride),
                    height,
                    Bitmap.Config.ARGB_8888
            );
            padded.copyPixelsFromBuffer(buffer);
            if (padded.getWidth() == width) return padded;
            Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, width, height);
            padded.recycle();
            return cropped;
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    /** 1.0.69 (D69-1) + 1.0.91: ждём кадр после дренажа; при таймауте — fallback на свежий или сохранённый кадр. */
    private void pollCleanFrame(final Bitmap uiBmp, final Bitmap fallbackBmp, final DualFrameCallback cb,
                                final int drained, final long drainT) {
        Bitmap clean = acquireCurrentScreenBitmap();
        long waited = android.os.SystemClock.uptimeMillis() - drainT;
        if (clean != null) {
            if (fallbackBmp != null) { try { fallbackBmp.recycle(); } catch (Exception ignored) {} }
            finishCleanGrab(uiBmp, clean, cb, drained, waited, 0);
            return;
        }
        if (waited >= 250L && waited < 275L && virtualDisplay != null && imageReader != null) {
            try {
                virtualDisplay.setSurface(imageReader.getSurface());
            } catch (Throwable ignored) {}
        }
        if (waited >= CLEAN_FRAME_DEADLINE_MS) {
            Bitmap fb = acquireCurrentScreenBitmap();
            if (fb != null) {
                if (fallbackBmp != null) { try { fallbackBmp.recycle(); } catch (Exception ignored) {} }
                finishCleanGrab(uiBmp, fb, cb, drained, waited, 1);
            } else {
                finishCleanGrab(uiBmp, (fallbackBmp != null && !fallbackBmp.isRecycled()) ? fallbackBmp : null,
                        cb, drained, waited, 1);
            }
            return;
        }
        mainHandler.postDelayed(() -> pollCleanFrame(uiBmp, fallbackBmp, cb, drained, drainT), 20);
    }

    private void finishCleanGrab(final Bitmap uiBmp, final Bitmap cleanBmp, final DualFrameCallback cb,
                                 final int drained, final long waited, final int fallback) {
        setAllOverlaysCaptureHidden(false);
        AppState st = AppState.get();
        if (st != null) {
            st.enqueueLogEvent("cv", "ЧИСТЫЙ КАДР", "clean frame: drained=" + drained + " waitMs=" + waited
                    + " fallback=" + fallback
                    + " reader=" + (imageReader != null ? "ok" : "null")
                    + " proj=" + (mediaProjection != null ? "ok" : "null")
                    + " ui=" + (uiBmp != null && !uiBmp.isRecycled() ? "ok" : "null")
                    + " clean=" + (cleanBmp != null && !cleanBmp.isRecycled() ? "ok" : "null"), null, false);
        }
        cb.onDualCaptured(uiBmp, cleanBmp);
    }

    /**
     * [↻ Обн.] — Re-detects screen hex board geometry in ~80 ms, snaps AR target circles 1-2-3
     * right back onto true hex centers, and resets any accidentally shifted top/bottom strips!
     */
    private void triggerRecalibrateAndSnap() {
        if (isBusyScanning) return;
        if (imageReader == null || mediaProjection == null) {
            ensureDefaultGeometry();
            snapWindowsToIdealPositions();
            refreshOverlayUi();
            Toast.makeText(this, "Позиции панелей сброшены по умолчанию", Toast.LENGTH_SHORT).show();
            return;
        }
        isBusyScanning = true;
        captureUiThenCleanFrame(115, this::handleDualRecalibrate);
    }

    private void handleDualRecalibrate(final Bitmap uiBmp, final Bitmap captured) {
        if (captured == null) {
            if (uiBmp != null) { try { uiBmp.recycle(); } catch (Exception ignored) {} }
            isBusyScanning = false;
            snapWindowsToIdealPositions();
            refreshOverlayUi();
            Toast.makeText(this, "Панели выровнены (слегка коснитесь игры для точного кадра)", Toast.LENGTH_SHORT).show();
            return;
        }
        final Bitmap finalBmp = captured;
        runOnWorkerSafe("калибровка", () -> {
            try {
                AppState st = AppState.get();
                st.ensureInitialized(getApplicationContext());
                String uiScreenId = (uiBmp != null && st.saveUiScreenshots)
                        ? LogScreenStore.saveScreenBitmap(getApplicationContext(), uiBmp, "КАЛИБР_ВИД") : null;
                String screenId = LogScreenStore.saveScreenBitmap(getApplicationContext(), finalBmp, "КАЛИБР");
                Map<Integer, SolverEngine.StageCfg> stages = SolverEngine.getStages(getApplicationContext());
                SolverEngine.ScreenBoardGeometry geo = SolverEngine.detectScreenBoardGeometry(
                        finalBmp, st.stageNo, st.rotationDeg, st.userCalibration, st.customPalette, stages
                );
                final int manualRot;
                synchronized (st) {
                    st.screenGeo = geo;
                    if (geo != null && geo.calibratedFromScreen) {
                        saveCalibratedGeo(geo, realScreenW, realScreenH);
                        st.enqueueLogEvent("save", "ТРАФИК",
                                "GEO сохранён в кэш: stage=" + geo.stageNo + " rot=" + geo.rotationDeg
                                        + " " + realScreenW + "x" + realScreenH,
                                null, false);
                    } else {
                        st.enqueueLogEvent("save", "ТРАФИК",
                                "GEO НЕ сохранён: calibrated=false stage=" + st.stageNo,
                                null, false);
                    }
                    manualRot = st.rotationDeg;
                    st.enqueueLogEvent(
                            "cv",
                            "КАЛИБР",
                            "↻ Привязка геометрии экрана (Этап " + st.stageNo
                                    + (manualRot != 0 ? (", ручной угол " + manualRot + "°") : "") + ")",
                            null,
                            false,
                            screenId,
                            uiScreenId
                    );
                    st.hasPendingNativeUpdate = true;
                }
                if (uiBmp != null) { try { uiBmp.recycle(); } catch (Exception ignored) {} }
                finalBmp.recycle();
                mainHandler.post(() -> {
                    isBusyScanning = false;
                    snapWindowsToIdealPositions();
                    refreshOverlayUi();
                    MainActivity.notifyNativeStateUpdated();
                    String rotNote = manualRot != 0 ? (" · ракурс " + manualRot + "°") : "";
                    Toast.makeText(this, "✓ Кружки 1–2–3 и полоски привязаны" + rotNote, Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                e.printStackTrace();
                if (uiBmp != null) { try { uiBmp.recycle(); } catch (Exception ignored) {} }
                try { finalBmp.recycle(); } catch (Exception ignored) {}
                mainHandler.post(() -> {
                    isBusyScanning = false;
                    snapWindowsToIdealPositions();
                    refreshOverlayUi();
                });
            }
        });
    }

    /** F1: кнопка «▶ Начать / ✓ Завершить» — ручное управление сессией уровня вместо автоскана по таймеру. */
    private void onLevelSessionClicked() {
        AppState st = AppState.get();
        if (levelSessionActive) {
            // «Завершить»: снять pending diffs и план; трафик-слушатель, этап и доску не трогаем.
            levelSessionActive = false;
            st.sessionActive = false;
            st.discardPendingDiffs();
            st.lastPlan = null;
            frozenTrioSeqs.clear();
            frozenRefreezeOnce = false;
            clearMarkerSnap("session-end");
            st.enqueueLogEvent("save", "ТРАФИК", "Сессия уровня завершена вручную (сверка и план сброшены)", null, false);
            st.hasPendingNativeUpdate = true;
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
            return;
        }
        // «Начать» (в т.ч. повторное нажатие при активной сессии = перезапуск старта): снять pending diffs и повторить шаги старта.
        st.discardPendingDiffs();
        levelSessionActive = true;
        st.sessionActive = true;
        sessionSkipLogged = false;
        // 1.0.92+: если трафик/автосейв уже закоммитили доску и руку этой партии —
        // стартуем сессию сразу от трафика, без захвата экрана (на статичном экране ImageReader пуст).
        final Map<Integer, List<SolverEngine.Layer>> twStart;
        final boolean trafficReadyForStart;
        synchronized (TrafficState.class) {
            boolean passOkStart = TrafficState.passId > 0
                    && st.stageNo >= 1
                    && TrafficState.passId == st.stageNo + 1000;
            twStart = passOkStart
                    ? TrafficState.snapshotWindowWaits()
                    : java.util.Collections.emptyMap();
            trafficReadyForStart = passOkStart
                    && st.cells != null
                    && !TrafficState.incomplete
                    && "commit".equals(lastReplayOutcome)
                    && twStart != null
                    && !twStart.isEmpty();
        }
        if (trafficReadyForStart) {
            ensureDefaultGeometry();
            final boolean needAutoCalibrate = (st.screenGeo == null || !st.screenGeo.calibratedFromScreen);
            st.enqueueLogEvent("save", "ТРАФИК",
                    "Старт сессии по трафику (без скана): Эт." + st.stageNo + " счёт=" + st.curScore
                            + (needAutoCalibrate ? " + авто-калибровка GEO" : ""),
                    null, false);
            st.hasPendingNativeUpdate = true;
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
            runOnWorkerSafe("старт по трафику", () -> {
                synchronized (st) {
                    if (!levelSessionActive || !st.sessionActive || st.cells == null) return;
                    Map<Integer, SolverEngine.StageCfg> stagesStart = SolverEngine.getStages(getApplicationContext());
                    SolverEngine.StageCfg scfgStart = stagesStart.get(st.stageNo);
                    int tgtStart = (scfgStart != null) ? scfgStart.targetScore : 0;
                    int emptyStart = 0;
                    for (int cidS = 1; cidS <= SolverEngine.MAX_POS_COUNT; cidS++) {
                        if (st.cells[cidS] != null && st.cells[cidS].isEmptyPlaceable()) emptyStart++;
                    }
                    String modeStart = (st.mode != null && !"survival".equals(st.mode) && !"oracle".equals(st.mode) && emptyStart <= 6)
                            ? "survival" : st.mode;
                    String winSigStart = winSigNow();
                    long t0Start = System.nanoTime();
                    st.lastSolveWaits = twStart;
                    st.lastPlan = SolverEngine.solveBestPlan(
                            st.cells, twStart, st.curScore, tgtStart, modeStart, st.stageNo, false,
                            resolveFutureQueueFromTraffic(st)
                    );
                    if (TrafficState.windowSize() == 3) st.scoreMismatchWarning = "";
                    long msStart = (System.nanoTime() - t0Start) / 1_000_000L;
                    logPlanLine(st, modeStart, "traffic", st.lastPlan, msStart);
                    lastSolvedWindowSig = winSigStart;
                    freezeTrioAtSolve(winSigStart, "traffic");
                    captureMarkerSnap(st.lastPlan, "traffic", winSigStart);
                    st.hasPendingNativeUpdate = true;
                }
                mainHandler.post(() -> {
                    refreshOverlayUi();
                    MainActivity.notifyNativeStateUpdated();
                    if (needAutoCalibrate && levelSessionActive
                            && (st.screenGeo == null || !st.screenGeo.calibratedFromScreen)) {
                        triggerRecalibrateAndSnap();
                    }
                });
            });
            return;
        }
        st.enqueueLogEvent("save", "ТРАФИК", "Старт сессии уровня: скан этапа и руки", null, false);
        st.hasPendingNativeUpdate = true;
        refreshOverlayUi();
        MainActivity.notifyNativeStateUpdated();
        triggerScreenScan(false);
    }

    private void triggerScreenScan(final boolean advancePrevPlanFirst) {
        if (isBusyScanning) return;
        if (AnalysisChannel.isPending()) {
            Toast.makeText(this, "🧠 Анализ ещё идёт — подождите план…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (imageReader == null || mediaProjection == null) {
            Toast.makeText(this, "Разрешение на захват не активно — запустите оверлей из приложения", Toast.LENGTH_SHORT).show();
            return;
        }
        isBusyScanning = true;
        captureUiThenCleanFrame(135, (uiBmp, cleanBmp) -> {
            AppState.get().pendingDiffResult = null;
            processCapturedSolveFrames(advancePrevPlanFirst, uiBmp, cleanBmp);
        });
    }

    // ===== 🧠 Внешний анализ уровня: состояние → GitHub → план → AR-метки =====

    /** Отправляет снапшот состояния на анализ; при ответе план подменяет st.lastPlan (метки). */
    private void startRemoteAnalysis(final AppState st, final SolverEngine.StageCfg stg) {
        try {
            JSONObject snap = st.buildCurrentSnapshotJson();
            snap.put("targetScore", stg.targetScore);
            snap.put("mode", st.mode != null ? st.mode : "balanced");
            final String stateStr = snap.toString();
            AnalysisChannel.sendState(stateStr, new AnalysisChannel.SendCallback() {
                @Override public void onSent(final String id) {
                    mainHandler.post(() -> {
                        analysisHandler.removeCallbacks(analysisPollRunnable);
                        analysisHandler.postDelayed(analysisPollRunnable, AnalysisChannel.pollIntervalMs());
                        st.enqueueLogEvent("save", "АНАЛИЗ",
                                "📤 Запрос <b>" + id + "</b> отправлен на анализ — ждём план",
                                null, false);
                        st.hasPendingNativeUpdate = true;
                        refreshOverlayUi();
                        MainActivity.notifyNativeStateUpdated();
                    });
                }
                @Override public void onFail(final String id, final String error) {
                    mainHandler.post(() -> {
                        AppState s = AppState.get();
                        s.enqueueLogEvent("save", "АНАЛИЗ",
                                "⚠ Отправка состояния не удалась (" + error + ") — план локальный",
                                null, false);
                        s.hasPendingNativeUpdate = true;
                        refreshOverlayUi();
                        MainActivity.notifyNativeStateUpdated();
                    });
                }
            });
        } catch (Exception e) {
            android.util.Log.w("AnalysisChannel", "startRemoteAnalysis failed", e);
        }
    }

    /** Один тик опроса resp_<id>.json (планируется сам через analysisHandler). */
    private void pollAnalysisResponse() {
        if (!AnalysisChannel.isPending()) return;
        if (System.currentTimeMillis() > AnalysisChannel.sentAt() + AnalysisChannel.TIMEOUT_MS) {
            AnalysisChannel.cancel();
            AppState s = AppState.get();
            s.enqueueLogEvent("save", "АНАЛИЗ",
                    "⚠ Анализ не ответил за " + (AnalysisChannel.TIMEOUT_MS / 1000) + " с — оставлен локальный план",
                    null, false);
            s.hasPendingNativeUpdate = true;
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
            return;
        }
        AnalysisChannel.pollOnce(new AnalysisChannel.PollCallback() {
            @Override public void onResponse(final String id, final JSONObject resp) {
                mainHandler.post(() -> applyRemotePlan(resp));
            }
            @Override public void onMissing() {
                analysisHandler.postDelayed(analysisPollRunnable, AnalysisChannel.pollIntervalMs());
            }
            @Override public void onError(final String error) {
                // Сетевые сбои не прерывают ожидание — повторяем до таймаута.
                analysisHandler.postDelayed(analysisPollRunnable, AnalysisChannel.pollIntervalMs());
            }
        });
    }

    /** Принимает план от анализа: st.lastPlan = план → лог + AR-метки на поле. */
    private void applyRemotePlan(final JSONObject resp) {
        analysisHandler.removeCallbacks(analysisPollRunnable);
        try {
            SolverEngine.SolvePlan plan = AnalysisChannel.parsePlan(resp);
            AppState st = AppState.get();
            synchronized (st) {
                st.enqueueLogEvent("save", "АНАЛИЗ",
                        "✅ План анализа получен (id " + resp.optString("id", "?") + ")", null, false);
                if (plan == null || plan.steps == null || plan.steps.isEmpty()) {
                    String note = resp.optString("note", resp.optString("status", "план не найден"));
                    st.enqueueLogEvent("save", "АНАЛИЗ",
                            "⚠ Анализ: " + note + " — оставлен локальный план", null, false);
                } else if (!solveAllowed(st)) {
                    // 1.0.66 (п.1): план анализа до «Начать» не принимаем
                } else if (trioFrozenActive()) {
                    st.enqueueLogEvent("save", "АНАЛИЗ", "план анализа не применён: трио заморожено", null, false);
                } else {
                    st.lastPlan = plan;
                    freezeTrioAtSolve(winSigNow(), "screen");
                    captureMarkerSnap(plan, "screen", winSigNow());
                    st.lastPredHandText = (plan.predictedHandText != null) ? plan.predictedHandText : "";
                    List<String> subs = new ArrayList<>();
                    int pSc = st.curScore;
                    for (SolverEngine.StepMove sm : plan.steps) {
                        subs.add("Ход " + sm.stepNum + ": слот #" + sm.slotId + " ("
                                + SolverEngine.formatLayersPlain(sm.cardLayers)
                                + ") → клетка #" + sm.targetCellId + " | " + pSc + " → " + sm.scoreAfter);
                        pSc = sm.scoreAfter;
                    }
                    if (plan.recommendReroll) {
                        subs.add("⚠ Рекомендован 🔄 Перемешать"
                                + ((plan.rerollReason != null && !plan.rerollReason.isEmpty())
                                        ? ": " + plan.rerollReason : ""));
                    }
                    if (plan.hammerCellId > 0 && plan.hammerReasonRu != null && !plan.hammerReasonRu.isEmpty()) {
                        subs.add("💡 " + plan.hammerReasonRu);
                    }
                    if (plan.predictedHandText != null && !plan.predictedHandText.isEmpty()) {
                        subs.add("🔮 Прогноз сл.руки: " + plan.predictedHandText);
                    }
                    st.enqueueLogEvent("save", "АНАЛИЗ",
                            "🧠 План анализа: <b>" + plan.steps.size() + " ход(ов)</b> → итог "
                                    + plan.finalScore + (plan.isWin ? " ✅ ЦЕЛЬ" : "")
                                    + " · пусто " + plan.finalEmptyCells,
                            subs, false);
                }
                st.hasPendingNativeUpdate = true;
            }
        } catch (Exception e) {
            android.util.Log.w("AnalysisChannel", "applyRemotePlan failed", e);
        } finally {
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
        }
    }

    private void triggerBoardDiffScan(final boolean mergeWithPrevAngle) {
        if (isBusyScanning) return;
        if (imageReader == null || mediaProjection == null) {
            Toast.makeText(this, "Разрешение на захват не активно — запустите оверлей из приложения", Toast.LENGTH_SHORT).show();
            return;
        }
        isBusyScanning = true;
        captureUiThenCleanFrame(145, (uiBmp, cleanBmp) -> processCapturedBoardDiffFrames(mergeWithPrevAngle, uiBmp, cleanBmp));
    }

    private Bitmap acquireCurrentScreenBitmap() {
        Bitmap captured = null;
        Image image = null; // 1.0.69 (D69-1): Image закрывается при любом исходе
        try {
            image = imageReader != null ? imageReader.acquireLatestImage() : null;
            if (image != null) {
                int width = image.getWidth();
                int height = image.getHeight();
                Image.Plane[] planes = image.getPlanes();
                ByteBuffer buffer = planes[0].getBuffer();
                int pixelStride = planes[0].getPixelStride();
                int rowStride = planes[0].getRowStride();
                int rowPadding = rowStride - pixelStride * width;

                Bitmap padded = Bitmap.createBitmap(
                        width + Math.max(0, rowPadding / pixelStride),
                        height,
                        Bitmap.Config.ARGB_8888
                );
                padded.copyPixelsFromBuffer(buffer);
                image.close();
                image = null;

                if (padded.getWidth() == width) {
                    captured = padded;
                } else {
                    captured = Bitmap.createBitmap(padded, 0, 0, width, height);
                    padded.recycle();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            if (image != null) {
                try { image.close(); } catch (Exception ignored) {}
            }
        }
        return captured;
    }

    private void processCapturedBoardDiffFrames(
            final boolean mergeWithPrevAngle,
            final Bitmap uiBmp,
            final Bitmap captured
    ) {
        Bitmap useBmp = captured;
        final boolean usingUiFallback = (useBmp == null && uiBmp != null && !uiBmp.isRecycled());
        if (usingUiFallback) {
            useBmp = uiBmp;
            AppState stFb = AppState.get();
            if (stFb != null) {
                stFb.enqueueLogEvent("cv", "ЧИСТЫЙ КАДР",
                        "сверка fallback: использован uiBmp вместо captured=null", null, false);
            }
        }
        if (useBmp == null) {
            isBusyScanning = false;
            AppState stFail = AppState.get();
            if (stFail != null) {
                stFail.enqueueLogEvent("cv", "ЧИСТЫЙ КАДР",
                        "сверка отменена: captured=null и uiBmp=null reader="
                                + (imageReader != null ? "ok" : "null")
                                + " proj=" + (mediaProjection != null ? "ok" : "null"), null, false);
            }
            Toast.makeText(this, "⚠ Кадр ещё не обновился — слегка коснитесь игры и нажмите ещё раз", Toast.LENGTH_SHORT).show();
            return;
        }

        final Bitmap finalBmp = useBmp;
        final Bitmap uiForLog = usingUiFallback ? null : uiBmp;
        runOnWorkerSafe("сверка", () -> {
            try {
                AppState st = AppState.get();
                st.ensureInitialized(getApplicationContext());
                String baseTag = mergeWithPrevAngle ? "ДОСКАН" : "СВЕРКА";
                String uiScreenId = (uiForLog != null && st.saveUiScreenshots && !areBitmapsVisuallyIdentical(uiForLog, finalBmp))
                        ? LogScreenStore.saveScreenBitmap(getApplicationContext(), uiForLog, baseTag + "_ВИД") : null;
                String screenId = LogScreenStore.saveScreenBitmap(
                        getApplicationContext(), finalBmp, baseTag
                );
                Map<Integer, SolverEngine.StageCfg> stages = SolverEngine.getStages(getApplicationContext());

                // F6: геометрия переиспользуется при тех же stage/rotation (как M2 в пути Руки);
                // detect — только при отсутствии/несовпадении. «↻ Обн.» детектит в своём пути (калибровка).
                final SolverEngine.ScreenBoardGeometry prevGeo = st.screenGeo;
                // G1: переиспользуем только калиброванную (detect с экрана); дефолт ensureDefaultGeometry — нет
                // 1.0.68 (D68-1): reuse — и тот же W×H кадра, на котором калибровали (смена разрешения → detect)
                final boolean geoReused = prevGeo != null && prevGeo.calibratedFromScreen
                        && prevGeo.stageNo == st.stageNo && prevGeo.rotationDeg == st.rotationDeg
                        && st.geoScreenW == finalBmp.getWidth() && st.geoScreenH == finalBmp.getHeight();
                final SolverEngine.ScreenBoardGeometry geo = geoReused ? prevGeo : SolverEngine.detectScreenBoardGeometry(
                        finalBmp, st.stageNo, st.rotationDeg, st.userCalibration, st.customPalette, stages
                );

                synchronized (st) {
                    st.screenGeo = geo;
                    if (geo != null && geo.calibratedFromScreen && !geoReused) {
                        st.geoScreenW = finalBmp.getWidth(); // 1.0.68 D68-1: W×H калибровки
                        st.geoScreenH = finalBmp.getHeight();
                        saveCalibratedGeo(geo, realScreenW, realScreenH);
                    }
                    if (geo != null) {
                        // F6: cal-строка скана — видно по логу, что за геометрия легла в сверку
                        st.enqueueLogEvent("cv", baseTag, String.format(java.util.Locale.US,
                                "геометрия %s: cx=%.4f cy=%.4f sx=%.4f sy=%.4f calibratedFromScreen=%s",
                                geoReused ? "переиспользована" : "детект",
                                geo.centerXNorm, geo.centerYNorm, geo.scaleXNorm, geo.scaleYNorm,
                                geo.calibratedFromScreen), null, false);
                        // G5-5: GEO-строка — источник геометрии (reused/detect/default) и параметры
                        st.enqueueLogEvent("cv", baseTag, String.format(java.util.Locale.US,
                                "GEO src=%s cal=%s cx=%.4f cy=%.4f sx=%.4f sy=%.4f rot=%d screen=%dx%d",
                                geoReused ? "reused" : (geo.calibratedFromScreen ? "detect" : "default"),
                                geo.calibratedFromScreen,
                                geo.centerXNorm, geo.centerYNorm, geo.scaleXNorm, geo.scaleYNorm,
                                st.rotationDeg, finalBmp.getWidth(), finalBmp.getHeight()), null, false);
                    }
                    SolverEngine.BoardDiffResult prevRes = mergeWithPrevAngle ? st.pendingDiffResult : null;
                    SolverEngine.BoardDiffResult diffRes = SolverEngine.computeOrMergeBoardDiffFromBitmap(
                            finalBmp, st.cells, st.stageNo, st.curScore, st.rotationDeg,
                            st.userCalibration, st.customPalette, stages, prevRes,
                            st.waits, st.lastPlan, st.causalHistory
                    );
                    diffRes.lastScreenId = screenId != null ? screenId : "";
                    diffRes.uiScreenId = uiScreenId != null ? uiScreenId : "";
                    syncRotationFromDiff(st, diffRes); // 1.0.68 (D68-1): детектируемая ротация — авторитетна
                    applyScanStabilityGuard(st, diffRes); // 1.0.68 (D68-2): страж от флип-флопа скана
                    if (st.screenGeo != null) st.screenGeo.rotationDeg = st.rotationDeg;

                    if (diffRes.unreliableFrame) {
                        // 1.0.71 (D71-4): тост/перекрытие поверх клеток — кадр не применён, сверка не обновлена
                        st.enqueueLogEvent(
                                "cv",
                                "СВЕРКА",
                                "кадр ненадёжен: тост/перекрытие",
                                null,
                                false,
                                screenId,
                                uiScreenId
                        );
                    } else if (diffRes.invalidFrame && prevRes != null) {
                        final String warnMsg = diffRes.occlusionGuidanceRu;
                        st.enqueueLogEvent(
                                "cv",
                                "СВЕРКА",
                                "⚠ Пропущен пустой/чёрный кадр при доскане — сохранён предыдущий скан сверки",
                                null,
                                false,
                                screenId,
                                uiScreenId
                        );
                        mainHandler.post(() -> Toast.makeText(
                                CaptureOverlayService.this,
                                (warnMsg != null && !warnMsg.isEmpty()) ? warnMsg : "⚠ Поле игры не видно на кадре!",
                                Toast.LENGTH_LONG
                        ).show());
                    } else {
                        st.pendingDiffResult = diffRes;
                        checkHandsVsTraffic(st, diffRes.scannedWaits); // 1.0.71 D71-2
                        List<String> diffSubs = new ArrayList<>();
                        if (diffRes.causalDiagnosisRu != null && !diffRes.causalDiagnosisRu.isEmpty()) {
                            // аудит: без трафика честно пишем, что сравнение шло с экранной доской
                            if (diffRes.diffs.isEmpty() && !"traffic".equals(lastBoardSource)
                                    && diffRes.causalDiagnosisRu.contains("совпадает")) {
                                diffSubs.add("доска только экран — состав не подтверждён трафиком"); // 1.0.71 D71-3
                            } else {
                                diffSubs.add(diffRes.causalDiagnosisRu);
                            }
                        }
                        if (diffRes.occlusionGuidanceRu != null && !diffRes.occlusionGuidanceRu.isEmpty()) {
                            diffSubs.add(diffRes.occlusionGuidanceRu);
                        }
                        for (SolverEngine.CellDiff d : diffRes.diffs) {
                            diffSubs.add("• Клетка #" + d.cellId + ": в прилож. ["
                                    + SolverEngine.formatLayersPlain(d.appLayers) + "] ↔ решение ["
                                    + SolverEngine.formatLayersPlain(d.gameLayers) + "]");
                        }
                        String angleTag = diffRes.invalidFrame
                                ? " · ПУСТОЙ КАДР"
                                : (!diffRes.detectedTurnBadge.isEmpty()
                                        ? (" · поворот " + diffRes.detectedTurnBadge)
                                        : ((diffRes.scannedAngles != null && diffRes.scannedAngles.size() > 1)
                                                ? (" · ракурсов: " + diffRes.scannedAngles.size()) : ""));
                        st.enqueueLogEvent(
                                "cv",
                                "СВЕРКА",
                                "🔍 " + (mergeWithPrevAngle ? "Досканирование ракурса" : "Сверка поля с игрой")
                                        + " (Этап " + diffRes.stageNo + angleTag
                                        + ", Счёт экрана: " + (diffRes.detectedScore >= 0 ? diffRes.detectedScore : st.curScore)
                                        + ", в решалке: " + st.curScore
                                        + ", доска: " + ("traffic".equals(lastBoardSource) ? "трафик" : "только экран")
                                        + ", отличий: <b>" + diffRes.diffs.size() + "</b>)",
                                diffSubs,
                                false,
                                screenId,
                                uiScreenId
                        );
                    }
                    st.hasPendingNativeUpdate = true;
                }
                if (uiForLog != null) { try { uiForLog.recycle(); } catch (Exception ignored) {} }
                finalBmp.recycle();
            } catch (Exception e) {
                e.printStackTrace();
                if (uiForLog != null) { try { uiForLog.recycle(); } catch (Exception ignored) {} }
                try { finalBmp.recycle(); } catch (Exception ignored) {}
            } finally {
                mainHandler.post(() -> {
                    isBusyScanning = false;
                    if (!userMovedBottom) autoAdjustBottomStripIfCalibrated();
                    refreshOverlayUi();
                    MainActivity.notifyNativeStateUpdated();
                });
            }
        });
    }

    private void processCapturedSolveFrames(
            final boolean advancePrevPlanFirst,
            final Bitmap uiBmp,
            final Bitmap captured
    ) {
        Bitmap useBmp = captured;
        final boolean usingUiFallback = (useBmp == null && uiBmp != null && !uiBmp.isRecycled());
        if (usingUiFallback) {
            useBmp = uiBmp;
            AppState stFb = AppState.get();
            if (stFb != null) {
                stFb.enqueueLogEvent("cv", "ЧИСТЫЙ КАДР",
                        "старт/рука fallback: использован uiBmp вместо captured=null", null, false);
            }
        }
        if (useBmp == null) {
            isBusyScanning = false;
            AppState stFail = AppState.get();
            if (stFail != null) {
                if (!advancePrevPlanFirst) {
                    levelSessionActive = false;
                    stFail.sessionActive = false;
                }
                stFail.enqueueLogEvent("cv", "ЧИСТЫЙ КАДР",
                        "старт скана отменён: captured=null и uiBmp=null reader="
                                + (imageReader != null ? "ok" : "null")
                                + " proj=" + (mediaProjection != null ? "ok" : "null"), null, false);
                stFail.hasPendingNativeUpdate = true;
            }
            Toast.makeText(this, "⚠ Кадр ещё не обновился — слегка коснитесь игры и нажмите ещё раз", Toast.LENGTH_SHORT).show();
            return;
        }

        final Bitmap finalBmp = useBmp;
        final Bitmap uiForLog = usingUiFallback ? null : uiBmp;
        runOnWorkerSafe("шаг+рука", () -> {
            try {
                AppState st = AppState.get();
                st.ensureInitialized(getApplicationContext());
                String baseTag = advancePrevPlanFirst ? "ШАГ_РУКА" : "РУКА";
                String uiScreenId = (uiForLog != null && st.saveUiScreenshots && !areBitmapsVisuallyIdentical(uiForLog, finalBmp))
                        ? LogScreenStore.saveScreenBitmap(getApplicationContext(), uiForLog, baseTag + "_ВИД") : null;
                String screenId = LogScreenStore.saveScreenBitmap(
                        getApplicationContext(), finalBmp, baseTag
                );
                Map<Integer, SolverEngine.StageCfg> stages = SolverEngine.getStages(getApplicationContext());

                // Task #5: Stage scanning happens ONLY on «✋ Рука» (!advancePrevPlanFirst).
                // On «⏩ Шаг+Рука» (advancePrevPlanFirst == true), current stage is strictly locked!
                boolean allowStageScan = !advancePrevPlanFirst;
                SolverEngine.VisionOutput vo = SolverEngine.analyzeHeaderAndHandBitmap(
                        finalBmp, st.customPalette, stages, allowStageScan
                );
                // F1: если «Начать» нажали вне уровня (этап не определён) — сессия не стартует, этап и доску не трогаем.
                // 1.0.92+: но если трафик уже знает этап и закоммитил доску (например, fallback на uiBmp) — не отменяем старт.
                boolean trafficKnowsStage = TrafficState.passId > 0
                        && st.stageNo >= 1
                        && TrafficState.passId == st.stageNo + 1000
                        && "commit".equals(lastReplayOutcome)
                        && !TrafficState.incomplete;
                if (levelSessionActive && !advancePrevPlanFirst && vo.detectedStageNo < 1 && trafficKnowsStage) {
                    vo.detectedStageNo = st.stageNo;
                    st.enqueueLogEvent("save", "ТРАФИК",
                            "Этап не считан с экрана — взят из трафика: Эт." + st.stageNo, null, false);
                }
                if (levelSessionActive && !advancePrevPlanFirst && vo.detectedStageNo < 1) {
                    levelSessionActive = false;
                    st.sessionActive = false;
                    st.lastPlan = null; // 1.0.66 (п.6): неопределённый этап — прежний план не живёт
                    clearMarkerSnap("unknown-stage");
                    st.enqueueLogEvent("save", "ТРАФИК", "Этап не определён — сессия уровня не начата", null, false);
                    st.hasPendingNativeUpdate = true;
                    mainHandler.post(() -> {
                        Toast.makeText(this, "Откройте уровень игры и нажмите Начать", Toast.LENGTH_LONG).show();
                        refreshOverlayUi();
                        MainActivity.notifyNativeStateUpdated();
                    });
                    return;
                }
                int targetGeoStage = (allowStageScan && vo.detectedStageNo >= 1 && stages.containsKey(vo.detectedStageNo))
                        ? vo.detectedStageNo : st.stageNo;
                // M2: геометрия переиспользуется, если уже построена для той же стадии и ракурса;
                // detect — только при отсутствии/несовпадении. Кнопки «Начать», «Сверка», «↻ Обн.»
                // детектят как раньше (их пути не тронуты).
                SolverEngine.ScreenBoardGeometry geo = st.screenGeo;
                // G1: дефолтная (не калиброванная с экрана) геометрия не переиспользуется
                if (geo == null || !geo.calibratedFromScreen || geo.stageNo != targetGeoStage || geo.rotationDeg != st.rotationDeg) {
                    geo = SolverEngine.detectScreenBoardGeometry(
                            finalBmp, targetGeoStage, st.rotationDeg, st.userCalibration, st.customPalette, stages
                    );
                }

                synchronized (st) {
                    st.stateSeq++;
                    st.screenGeo = geo;
                    if (geo != null && geo.calibratedFromScreen) {
                        saveCalibratedGeo(geo, realScreenW, realScreenH);
                    }
                    boolean stageSwitched = false;
                    if (!st.boardImportedFromFile && allowStageScan && vo.detectedStageNo >= 1 && stages.containsKey(vo.detectedStageNo) && vo.detectedStageNo != st.stageNo) {
                        st.stageNo = vo.detectedStageNo;
                        st.rotationDeg = 0;
                        if (st.screenGeo != null) st.screenGeo.rotationDeg = 0;
                        int initSc = Math.max(0, vo.detectedScore);
                        st.curScore = initSc;
                        st.cells = SolverEngine.createStageBoard(stages.get(st.stageNo), initSc);
                        st.approxCells.clear(); // 1.0.68 D68-3
                        st.lastPlan = null;
                        frozenTrioSeqs.clear();
                        frozenRefreezeOnce = false;
                        clearMarkerSnap("stage-switch");
                        AnalysisChannel.cancel();
                        st.causalHistory.clear();
                        st.scoreMismatchWarning = "";
                        stageSwitched = true;
                        st.enqueueLogEvent(
                                "save",
                                "ЭТАП",
                                "🔄 Автопереход на Этап " + st.stageNo + " (Счёт " + st.curScore + ")",
                                null,
                                true,
                                screenId,
                                uiScreenId
                        );
                    } else if (!st.boardImportedFromFile && allowStageScan && vo.detectedScore == 0 && st.curScore > 0) {
                        SolverEngine.StageCfg curStg = stages.get(st.stageNo);
                        if (curStg != null) {
                            st.cells = SolverEngine.createStageBoard(curStg, 0);
                            st.approxCells.clear(); // 1.0.68 D68-3
                        }
                        st.curScore = 0;
                        st.rotationDeg = 0;
                        if (st.screenGeo != null) st.screenGeo.rotationDeg = 0;
                        st.lastPlan = null;
                        frozenTrioSeqs.clear();
                        frozenRefreezeOnce = false;
                        clearMarkerSnap("stage-switch");
                        AnalysisChannel.cancel();
                        st.causalHistory.clear();
                        st.scoreMismatchWarning = "";
                        stageSwitched = true;
                        st.enqueueLogEvent(
                                "save",
                                "ЭТАП",
                                "🔄 Перезапуск Этапа " + st.stageNo + " с 0 очков",
                                null,
                                true,
                                screenId,
                                uiScreenId
                        );
                    }

                    SolverEngine.StageCfg stg = stages.get(st.stageNo);
                    if (stg == null) stg = stages.get(1);

                    // Snapshot pre-step board, hand, score & plan BEFORE advancing moves (for causal history!)
                    SolverEngine.CellState[] histBoardBefore = st.cells != null ? SolverEngine.cloneBoard(st.cells) : null;
                    int histScoreBefore = st.curScore;
                    Map<Integer, List<SolverEngine.Layer>> histHandBefore = new HashMap<>();
                    for (int sid = 1; sid <= 3; sid++) {
                        List<SolverEngine.Layer> cp = new ArrayList<>();
                        List<SolverEngine.Layer> src = st.waits.get(sid);
                        if (src != null) for (SolverEngine.Layer l : src) cp.add(l.copy());
                        histHandBefore.put(sid, cp);
                    }
                    SolverEngine.SolvePlan histPlanBefore = st.lastPlan;

                    int simulatedAfterMoveScore = -1;
                    if (!stageSwitched && advancePrevPlanFirst) {
                        if (st.lastPlan != null && st.lastPlan.steps != null && !st.lastPlan.steps.isEmpty()) {
                            int prevSc = st.curScore;
                            List<String> moveSubs = new ArrayList<>();
                            for (SolverEngine.StepMove sm : st.lastPlan.steps) {
                                String gainTxt = sm.gainedScore > 0 ? ("+" + sm.gainedScore + " очк.") : "без сброса";
                                String line = "Слот #" + sm.slotId + " (" + SolverEngine.formatLayersPlain(sm.cardLayers)
                                        + ") -> Клетка #" + sm.targetCellId + " | " + gainTxt
                                        + " | Счёт: " + prevSc + " -> " + sm.scoreAfter + "/" + stg.targetScore;
                                if (sm.unlockedCells != null && !sm.unlockedCells.isEmpty()) {
                                    line += " | Открыты замки: " + sm.unlockedCells.toString();
                                }
                                moveSubs.add(line);
                                prevSc = sm.scoreAfter;
                            }
                            int beforeRoundScore = st.curScore;
                            st.applyLastPlanMoves();
                            simulatedAfterMoveScore = st.curScore;
                            String scrHdrNote = vo.detectedScore >= 0 ? (" | Счёт экрана: " + vo.detectedScore) : "";
                            st.enqueueLogEvent(
                                    "move",
                                    "ХОД",
                                    "⏩ Выполнен раунд из " + moveSubs.size() + " ход(ов) | Счёт: <b>"
                                            + beforeRoundScore + " → " + st.curScore + "</b>/" + stg.targetScore + scrHdrNote,
                                    moveSubs,
                                    true,
                                    screenId,
                                    uiScreenId
                            );
                        } else {
                            st.applyLastPlanMoves();
                        }
                    }

                    int prevAppScore = st.curScore;
                    if (vo.detectedScore >= 0) {
                        st.curScore = vo.detectedScore;
                    }

                    if (st.cells == null) {
                        st.cells = SolverEngine.createStageBoard(stg, st.curScore);
                        st.approxCells.clear(); // 1.0.68 D68-3
                    } else {
                        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                            SolverEngine.CellState cs = st.cells[cid];
                            if (cs != null && cs.exist == 1) {
                                if (cs.lockScore > 0 && st.curScore >= cs.lockScore) cs.lockScore = 0;
                                if (cs.lockCardScore > 0 && st.curScore >= cs.lockCardScore) cs.lockCardScore = 0;
                            }
                        }
                    }

                    // Measure per-step stack heights & 5x5 cell patches on cleanBmp and push CausalHistoryStep!
                    SolverEngine.VisionOutput stepBoardVo = SolverEngine.analyzeScreenshotBitmap(
                            finalBmp, stg, st.curScore, st.rotationDeg, st.userCalibration, st.customPalette, stages
                    );
                    if (advancePrevPlanFirst && histBoardBefore != null) {
                        st.pushCausalHistoryStep(SolverEngine.CausalHistoryStep.fromVision(
                                (int) st.stateSeq, "ХОД", histScoreBefore, st.curScore, vo.detectedScore,
                                histBoardBefore, st.cells, histHandBefore, histPlanBefore, stepBoardVo, st.rotationDeg
                        ));
                    }

                    // Auto-pickup board stacks when pressing «✋ Рука» on a freshly-switched stage or blank app board,
                    // OR auto-sync partial mid-round moves (1-2 played cards or safe prefix before 🔄 Перемешать)!
                    SolverEngine.BoardDiffResult autoDiff = null;
                    if (allowStageScan) {
                        int appOccupied = 0;
                        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                            SolverEngine.CellState cs = st.cells[cid];
                            if (cs != null && cs.exist == 1 && !cs.isLocked() && cs.hasBlocks()) appOccupied++;
                        }
                        int nonEmptyWaits = 0;
                        for (int sid = 1; sid <= 3; sid++) {
                            List<SolverEngine.Layer> wl = vo.waits.get(sid);
                            if (wl != null && !wl.isEmpty()) nonEmptyWaits++;
                        }

                        if ((stageSwitched && st.curScore > 0) || (!stageSwitched && appOccupied == 0 && st.curScore > 0)) {
                            SolverEngine.BoardDiffResult initDiff = SolverEngine.computeOrMergeBoardDiffFromBitmap(
                                    finalBmp, st.cells, st.stageNo, st.curScore, st.rotationDeg,
                                    st.userCalibration, st.customPalette, stages, null,
                                    st.waits, st.lastPlan, st.causalHistory
                            );
                            syncRotationFromDiff(st, initDiff); // 1.0.68 (D68-1)
                            // 1.0.78 fix5: защитный пересчёт screenGeo, если он сбросился в null
                            if (st.screenGeo == null) {
                                SolverEngine.ScreenBoardGeometry reGeo = SolverEngine.detectScreenBoardGeometry(
                                        finalBmp, st.stageNo, st.rotationDeg, st.userCalibration, st.customPalette, stages
                                );
                                if (reGeo != null) {
                                    st.screenGeo = reGeo;
                                    if (reGeo.calibratedFromScreen) {
                                        st.geoScreenW = finalBmp.getWidth();
                                        st.geoScreenH = finalBmp.getHeight();
                                        saveCalibratedGeo(reGeo, realScreenW, realScreenH);
                                    }
                                }
                            }
                            int autoLoaded = 0;
                            if (initDiff != null && initDiff.diffs != null) {
                                for (SolverEngine.CellDiff d : initDiff.diffs) {
                                    if (d.selected && d.gameLayers != null && !d.gameLayers.isEmpty()
                                            && st.cells[d.cellId] != null && st.cells[d.cellId].exist == 1
                                            && !st.cells[d.cellId].isLocked()
                                            && st.cells[d.cellId].layers.isEmpty()) {
                                        for (SolverEngine.Layer l : d.gameLayers) {
                                            st.cells[d.cellId].layers.add(l.copy());
                                        }
                                        st.cells[d.cellId].normalize();
                                        autoLoaded++;
                                    }
                                }
                            }
                            if (autoLoaded > 0) {
                                st.enqueueLogEvent(
                                        "cv",
                                        "АВТО-ПОЛЕ",
                                        "📋 Считаны стопки на поле игры при скане руки: <b>" + autoLoaded + " кл.</b>",
                                        null,
                                        true,
                                        screenId,
                                        uiScreenId
                                );
                            }
                        } else if (!stageSwitched && appOccupied > 0
                                && (vo.detectedScore < 0 || vo.detectedScore == prevAppScore)
                                && tryAutoSyncHammerOnHandScan(st, stepBoardVo, finalBmp, stg, stages, screenId, uiScreenId)) {
                            st.scoreMismatchWarning = "";
                        } else if (nonEmptyWaits >= 1 && nonEmptyWaits <= 2) {
                            boolean passOkMid = (TrafficState.passId <= 0) || (TrafficState.passId == st.stageNo + 1000);
                            // 1.0.88: старт уровня (без ходов) и полная рука трафика — баннер и автосинк/дифф не запускаем
                            boolean levelStartMid = st.curScore == 0 && replayBaseMoveCount == 0 && replayHandledSeqs.isEmpty();
                            boolean skipMid = levelStartMid || (passOkMid && TrafficState.windowSize() == 3);
                            boolean synced = !skipMid && tryAutoSyncMidRoundHand(
                                    st, vo, prevAppScore, nonEmptyWaits, finalBmp, stg, stages, screenId
                            );
                            if (skipMid) {
                                st.scoreMismatchWarning = "";
                            } else if (synced) {
                                st.scoreMismatchWarning = "";
                            } else {
                                st.scoreMismatchWarning = "⚠ В руке " + nonEmptyWaits + " из 3 стопок! Примените решение в сверке";
                                autoDiff = SolverEngine.computeOrMergeBoardDiffFromBitmap(
                                        finalBmp, st.cells, st.stageNo, st.curScore, st.rotationDeg,
                                        st.userCalibration, st.customPalette, stages, null,
                                        st.waits, st.lastPlan, st.causalHistory
                                );
                                if (autoDiff != null) {
                                    autoDiff.lastScreenId = screenId != null ? screenId : "";
                                    autoDiff.uiScreenId = uiScreenId != null ? uiScreenId : "";
                                }
                            }
                        } else if (nonEmptyWaits == 3
                                && st.lastPlan != null
                                && st.lastPlan.partialBeforeReroll
                                && !st.lastPlan.steps.isEmpty()
                                && vo.detectedScore >= 0
                                && vo.detectedScore == st.lastPlan.finalScore
                                && vo.detectedScore > prevAppScore) {
                            st.stateSeq++;
                            SolverEngine.StepMove lastPrefixStep = st.lastPlan.steps.get(st.lastPlan.steps.size() - 1);
                            st.cells = SolverEngine.cloneBoard(lastPrefixStep.boardAfter);
                            st.curScore = lastPrefixStep.scoreAfter;
                            List<String> prefSubs = new ArrayList<>();
                            int pSc = prevAppScore;
                            for (SolverEngine.StepMove sm : st.lastPlan.steps) {
                                prefSubs.add("Слот #" + sm.slotId + " (" + SolverEngine.formatLayersPlain(sm.cardLayers)
                                        + ") -> Клетка #" + sm.targetCellId + " | Счёт: " + pSc + " -> " + sm.scoreAfter);
                                pSc = sm.scoreAfter;
                            }
                            st.enqueueLogEvent(
                                    "move",
                                    "АВТО-ШАГ",
                                    "⏩ Автоучёт спасительного шага перед 🔄 Перемешать: <b>"
                                            + prevAppScore + " → " + st.curScore + "</b>/" + stg.targetScore,
                                    prefSubs,
                                    true,
                                    screenId,
                                    uiScreenId
                            );
                            st.scoreMismatchWarning = "";
                        } else {
                            st.scoreMismatchWarning = "";
                        }
                    }

                    // Instant Score-Desync Detector on «⏩ Шаг+Рука» (now powered by Causal History Engine!)
                    if (!stageSwitched && advancePrevPlanFirst && simulatedAfterMoveScore >= 0 && vo.detectedScore >= 0) {
                        if (vo.detectedScore != simulatedAfterMoveScore) {
                            st.scoreMismatchWarning = "⚠ Счёт игры (" + vo.detectedScore + ") ≠ расчёту (" + simulatedAfterMoveScore
                                    + ")! Подтвердите решение в «? Сверить»";
                            autoDiff = SolverEngine.computeOrMergeBoardDiffFromBitmap(
                                    finalBmp, st.cells, st.stageNo, st.curScore, st.rotationDeg,
                                    st.userCalibration, st.customPalette, stages, null,
                                    vo.waits, null, st.causalHistory
                            );
                            if (autoDiff != null) {
                                autoDiff.lastScreenId = screenId != null ? screenId : "";
                                autoDiff.uiScreenId = uiScreenId != null ? uiScreenId : "";
                            }
                            st.enqueueLogEvent(
                                    "cv",
                                    "РАССИНХРОН",
                                    "⚠ Счёт в игре (<b>" + vo.detectedScore + "</b>) не совпал с расчётом (<b>"
                                            + simulatedAfterMoveScore + "</b>) — найдено решение в сверке",
                                    null,
                                    false,
                                    screenId,
                                    uiScreenId
                            );
                        } else {
                            st.scoreMismatchWarning = "";
                        }
                    }

                    final boolean handFrameUnreliable = (vo.bannerBand != null);
                    if (handFrameUnreliable) {
                        // 1.0.71 (D71-4 п.2): кадр с тостом не перезаписывает waits руки
                        st.enqueueLogEvent("cv", "РУКА", "кадр ненадёжен: тост/перекрытие — рука не обновлена",
                                null, false, screenId, uiScreenId);
                    } else {
                        st.waits = vo.waits;
                    }
                    // 1.0.85: старт уровня без ходов — карточку «Изменилось клеток» не показываем
                    final boolean isLevelStartAutoDiff = st.curScore == 0 && replayBaseMoveCount == 0
                            && replayHandledSeqs.isEmpty() && vo.detectedScore <= 0;
                    st.pendingDiffResult = (!isLevelStartAutoDiff && autoDiff != null && autoDiff.diffs != null && !autoDiff.diffs.isEmpty()) ? autoDiff : null;
                    st.lastScreenshotDataUri = null;
                    st.lastCvAnalysisJson = null;
                    st.justScannedStage = allowStageScan;
                    if (stageSwitched || allowStageScan) {
                        st.dismissedModeAdviceKey = "";
                    }
                    int emptyPlaceableNow = 0;
                    for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                        if (st.cells[cid] != null && st.cells[cid].isEmptyPlaceable()) emptyPlaceableNow++;
                    }
                    String effectiveMode = st.mode != null ? st.mode : "balanced";
                    // Любым режимом (в т.ч. deep) на малом числе пустых клеток считаем
                    // как survival: лог222522 — deep при Пусто1-4 вигрызал поле до тупика.
                    if (!"survival".equals(effectiveMode) && emptyPlaceableNow <= 6) { // 1.0.85: порог 5→6
                        effectiveMode = "survival";
                    }
                    Map<Integer, List<SolverEngine.Layer>> waits1 = resolveWaitsFromTrafficOrScreen(st);
                    if ("traffic-window".equals(lastWaitsSource) && lastTrafficWindowSlots == 3 && lastScreenSeenSlots < 3) {
                        st.enqueueLogEvent("save", "РУКА",
                                "рука по трафику (экран видел " + lastScreenSeenSlots + "/3)", null, false);
                        // 1.0.85: ложный красный баннер «В руке N из 3» не выставляем — трафик отдал все 3 стопки
                    }
                    long t0_1 = System.nanoTime();
                    final boolean frozenHold1 = trioFrozenActive(); // 1.0.72: трио заморожено — screen-solve не заменяет план
                    if (frozenHold1) st.enqueueLogEvent("save", "РУКА", "трио заморожено — screen-solve план не заменяет", null, false);
                    final boolean planOk = solveAllowed(st) && !frozenHold1; // 1.0.66 (п.1): без сессии план не ставим
                    if (planOk) st.lastSolveWaits = waits1; // 1.0.66 (п.3)
                    // 1.0.85: пустая рука (waits1 пуст) — план не считаем
                    st.lastPlan = (planOk && !waits1.isEmpty()) ? SolverEngine.solveBestPlan(
                            st.cells, waits1, st.curScore, stg.targetScore, effectiveMode, st.stageNo, st.justScannedStage,
                            resolveFutureQueueFromTraffic(st)
                    ) : (frozenHold1 ? st.lastPlan : null);
                    long ms1 = (System.nanoTime() - t0_1) / 1_000_000L;
                    logPlanLine(st, effectiveMode, lastWaitsSource, st.lastPlan, ms1); // 1.0.86: фактический источник руки
                    // M1.1: рука решена ручным сканом — трафик не должен пересчитывать то же ТРИО;
                    // при окне < 3 (сжатие внутри руки) трио-сигнатуру не ставим
                    // 1.0.89: solve реально вызван в этом проходе (руку не видели — solve не считался, трио не морозим)
                    final boolean solvedNow = planOk && waits1 != null && !waits1.isEmpty();
                    if (solvedNow && TrafficState.windowSize() == 3) {
                        lastSolvedWindowSig = TrafficState.windowSignature();
                    }
                    if (solvedNow) {
                        freezeTrioAtSolve(winSigNow(), "screen");
                        captureMarkerSnap(st.lastPlan, "screen", winSigNow());
                    } else if (!frozenHold1) {
                        clearMarkerSnap("no-plan");
                    }
                    // Прогноз следующей руки — обновляется при каждом расчёте (все режимы).
                    st.lastPredHandText = (st.lastPlan != null && st.lastPlan.predictedHandText != null)
                            ? st.lastPlan.predictedHandText : "";
                    // Шанс прохождения (%) — ОТКЛЮЧЕНО по запросу (предсказание прохождения уровня).
                    // Старый код расчёта удалён; lastPassProbPct остаётся -1, оверлей % не показывает.
                    if (!advancePrevPlanFirst) {
                        st.pushCausalHistoryStep(SolverEngine.CausalHistoryStep.fromVision(
                                (int) st.stateSeq, "РУКА", st.curScore, st.curScore, vo.detectedScore,
                                st.cells, st.cells, st.waits, st.lastPlan, stepBoardVo, st.rotationDeg
                        ));
                    }

                    List<String> logSubs = new ArrayList<>();
                    String s1 = SolverEngine.formatLayersPlain(st.waits.get(1));
                    String s2 = SolverEngine.formatLayersPlain(st.waits.get(2));
                    String s3 = SolverEngine.formatLayersPlain(st.waits.get(3));
                    logSubs.add("Слот #1: " + s1 + " | Слот #2: " + s2 + " | Слот #3: " + s3);
                    // 1.0.66 (п.4): трафиковые waits тех же слотов (исходный slotId) — для сверки с экраном и рукой
                    logSubs.add("handTraffic=" + formatWaitsSlots(TrafficState.snapshotWindowWaits()));
                    if (st.lastPlan != null && st.lastPlan.deadlockStopAll) {
                        logSubs.add("🛑 СТОП! Безвыходный тупик (пусто кл.: 0) — ПАЧКИ НЕ СТАВИТЬ"
                                + (SolverEngine.boosterTipsAllowed(AppState.get() != null ? AppState.get().boostRefresh : -1)
                                        ? ", жмите 🔄 Перемешать" : "")
                                + (st.lastPlan.hammerCellId > 0 ? (" или 🔨 #" + st.lastPlan.hammerCellId) : ""));
                        if (st.lastPlan.hammerCellId > 0 && st.lastPlan.hammerReasonRu != null && !st.lastPlan.hammerReasonRu.isEmpty()) {
                            logSubs.add("💡 " + st.lastPlan.hammerReasonRu);
                        }
                    } else if (st.lastPlan != null && !st.lastPlan.steps.isEmpty()) {
                        StringBuilder psb = new StringBuilder(st.lastPlan.partialBeforeReroll
                                ? "💡 Безопасный частичный план (ПЕРЕД 🔄): " : "★ Лучший план: ");
                        for (SolverEngine.StepMove sm : st.lastPlan.steps) {
                            psb.append(sm.stepNum).append(") Слот #").append(sm.slotId).append("->#").append(sm.targetCellId).append(" ");
                        }
                        psb.append("| Итог ").append(st.lastPlan.finalScore).append(", Пусто ").append(st.lastPlan.finalEmptyCells);
                        if (st.lastPlan.partialBeforeReroll) psb.append(" [⛔ ДАЛЬШЕ СТОП → ЖМИТЕ 🔄 ПЕРЕМЕШАТЬ!]");
                        else if (st.lastPlan.recommendReroll) psb.append(" [⚠ РЕКОМЕНДОВАН БУСТЕР 🔄]");
                        logSubs.add(psb.toString());
                        if (st.lastPlan.hammerCellId > 0 && st.lastPlan.hammerReasonRu != null && !st.lastPlan.hammerReasonRu.isEmpty()) {
                            logSubs.add("💡 " + st.lastPlan.hammerReasonRu);
                        }
                    }
                    logSubs.add("📋 Поле: " + st.formatBoardSummaryPlain());
                    st.setBoosters(vo.boostHammer, vo.boostMove, vo.boostRefresh);
                    List<List<SolverEngine.Layer>> predH = SolverEngine.getLastNextHandPredicted();
                    if (predH != null && predH.size() == 3) {
                        logSubs.add("⏱ Прогноз сл.руки"
                                + (SolverEngine.getLastPredIsNear() ? " (по похожей руке)" : "")
                                + ": ⬅" + SolverEngine.formatLayersPlain(predH.get(0))
                                + " · ⬆" + SolverEngine.formatLayersPlain(predH.get(1))
                                + " · ➡" + SolverEngine.formatLayersPlain(predH.get(2)));
                    }
                    int predChk = SolverEngine.peekPredCheckForWaits(st.waits);
                    if (predChk >= 0) {
                        logSubs.add("⏱ Сверка прогноза: " + predChk + "/3"
                                + (predChk >= 3 ? " ✓" : (predChk == 2 ? " ⚠" : " ✗")));
                    }
                    if (vo.boostHammer >= 0 || vo.boostMove >= 0 || vo.boostRefresh >= 0) {
                        String bh = vo.boostHammer >= 0 ? String.valueOf(vo.boostHammer) : "?";
                        String bm = vo.boostMove >= 0 ? String.valueOf(vo.boostMove) : "?";
                        String br = vo.boostRefresh >= 0 ? String.valueOf(vo.boostRefresh) : "?";
                        logSubs.add("🎮 Бустеры: 🔨" + bh + " · ✚" + bm + " · 🔄" + br);
                    } else {
                        logSubs.add("🎮 Бустеры: панель не распознана");
                    }

                    String detScrInfo = (vo.detectedScore >= 0 ? (", экран: " + vo.detectedScore) : "")
                            + ", режим: " + (st.mode != null ? st.mode : "balanced")
                            + (handFrameUnreliable ? ", рука: кэш" : "");
                    st.enqueueLogEvent(
                            "cv",
                            "РУКА",
                            "✋ Скан руки (Этап " + st.stageNo + ", Счёт <b>" + st.curScore + "</b>/" + stg.targetScore
                                    + detScrInfo + "): ⬅" + s1 + " · ⬆" + s2 + " · ➡" + s3,
                            logSubs,
                            true,
                            screenId,
                            uiScreenId
                    );
                    // 🧠 Внешний анализ отключён (аудит): план считается локально, запрос на сервер не отправляется.
                    st.hasPendingNativeUpdate = true;
                }
            } catch (Exception e) {
                e.printStackTrace();
                AppState st = AppState.get();
                st.enqueueLogEvent("save", "РУКА", "ошибка скана руки: " + e.getMessage(), null, false);
                mainHandler.post(() -> Toast.makeText(this, "⚠ Ошибка скана — нажмите ещё раз", Toast.LENGTH_SHORT).show());
            } finally {
                if (uiForLog != null) { try { uiForLog.recycle(); } catch (Exception ignored) {} }
                try { finalBmp.recycle(); } catch (Exception ignored) {}
                mainHandler.post(() -> {
                    isBusyScanning = false;
                    if (!userMovedBottom) autoAdjustBottomStripIfCalibrated();
                    if (!userMovedTop) autoAdjustTopDockIfCalibrated();
                    refreshOverlayUi();
                    MainActivity.notifyNativeStateUpdated();
                });
            }
        });
    }

    /**
     * Exact automatic mid-round move synchronization when the user manually played 1 or 2 cards in the game
     * and then tapped «✋ Рука» (without pressing «⏩ Шаг+Рука»).
     * Uses exact multiset card matching + score verification + lightweight CV cell occupancy verification,
     * preserving 100% of hidden bottom layers on the board!
     */
    private boolean tryAutoSyncMidRoundHand(
            AppState st,
            SolverEngine.VisionOutput vo,
            int prevAppScore,
            int nonEmptyWaits,
            Bitmap finalBmp,
            SolverEngine.StageCfg stg,
            Map<Integer, SolverEngine.StageCfg> stages,
            String screenId
    ) {
        if (st.cells == null || st.waits == null) return false;
        int prevNonEmpty = 0;
        List<List<SolverEngine.Layer>> prevCards = new ArrayList<>();
        for (int sid = 1; sid <= 3; sid++) {
            List<SolverEngine.Layer> wl = st.waits.get(sid);
            if (wl != null && !wl.isEmpty()) {
                prevNonEmpty++;
                prevCards.add(wl);
            }
        }
        int playedCount = prevNonEmpty - nonEmptyWaits;
        if (playedCount < 1 || playedCount > 2) return false;

        boolean[] matchedPrev = new boolean[prevCards.size()];
        for (int sid = 1; sid <= 3; sid++) {
            List<SolverEngine.Layer> curW = vo.waits.get(sid);
            if (curW == null || curW.isEmpty()) continue;
            String curSig = SolverEngine.formatLayersPlain(curW);
            boolean found = false;
            for (int i = 0; i < prevCards.size(); i++) {
                if (!matchedPrev[i] && curSig.equals(SolverEngine.formatLayersPlain(prevCards.get(i)))) {
                    matchedPrev[i] = true;
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }

        List<List<SolverEngine.Layer>> missingCards = new ArrayList<>();
        for (int i = 0; i < prevCards.size(); i++) {
            if (!matchedPrev[i]) missingCards.add(prevCards.get(i));
        }
        if (missingCards.size() != playedCount) return false;

        int targetScoreNow = (vo.detectedScore >= 0) ? vo.detectedScore : st.curScore;
        SolverEngine.VisionOutput lazyBoardVo = null;

        // 1. Check if the user executed the exact prefix steps[0..playedCount-1] of st.lastPlan!
        if (st.lastPlan != null && st.lastPlan.steps != null && st.lastPlan.steps.size() >= playedCount) {
            boolean cardsMatchPrefix = true;
            boolean[] usedMissing = new boolean[missingCards.size()];
            for (int k = 0; k < playedCount; k++) {
                String stepSig = SolverEngine.formatLayersPlain(st.lastPlan.steps.get(k).cardLayers);
                boolean ok = false;
                for (int m = 0; m < missingCards.size(); m++) {
                    if (!usedMissing[m] && stepSig.equals(SolverEngine.formatLayersPlain(missingCards.get(m)))) {
                        usedMissing[m] = true;
                        ok = true;
                        break;
                    }
                }
                if (!ok) {
                    cardsMatchPrefix = false;
                    break;
                }
            }
            SolverEngine.StepMove endStep = st.lastPlan.steps.get(playedCount - 1);
            if (cardsMatchPrefix && (vo.detectedScore < 0 || endStep.scoreAfter == targetScoreNow)) {
                boolean verified = (endStep.scoreAfter > prevAppScore && vo.detectedScore >= 0);
                if (!verified) {
                    lazyBoardVo = SolverEngine.analyzeScreenshotBitmap(
                            finalBmp, stg, targetScoreNow, st.rotationDeg, st.userCalibration, st.customPalette, stages
                    );
                    verified = true;
                    for (int k = 0; k < playedCount; k++) {
                        int tCid = st.lastPlan.steps.get(k).targetCellId;
                        SolverEngine.CellState expAfter = endStep.boardAfter[tCid];
                        SolverEngine.CellState obsNow = lazyBoardVo.cells[tCid];
                        if (expAfter != null && expAfter.hasBlocks()) {
                            if (obsNow == null || !obsNow.hasBlocks() || obsNow.topColor() != expAfter.topColor()) {
                                verified = false;
                                break;
                            }
                        }
                    }
                }
                if (verified) {
                    st.stateSeq++;
                    st.cells = SolverEngine.cloneBoard(endStep.boardAfter);
                    st.curScore = endStep.scoreAfter;
                    List<String> subs = new ArrayList<>();
                    int pSc = prevAppScore;
                    for (int k = 0; k < playedCount; k++) {
                        SolverEngine.StepMove sm = st.lastPlan.steps.get(k);
                        subs.add("Слот #" + sm.slotId + " (" + SolverEngine.formatLayersPlain(sm.cardLayers)
                                + ") -> Клетка #" + sm.targetCellId + " | Счёт: " + pSc + " -> " + sm.scoreAfter);
                        pSc = sm.scoreAfter;
                    }
                    st.enqueueLogEvent(
                            "move",
                            "АВТО-ШАГ",
                            "⏩ Автоучёт сделанных шагов плана (" + playedCount + " из " + prevNonEmpty
                                    + "): <b>" + prevAppScore + " → " + st.curScore + "</b>/" + stg.targetScore,
                            subs,
                            true,
                            screenId
                    );
                    return true;
                }
            }
        }

        // 2. Fallback when playedCount == 1 and the user placed that 1 card onto a DIFFERENT empty cell!
        if (playedCount == 1) {
            List<SolverEngine.Layer> playedCard = missingCards.get(0);
            if (lazyBoardVo == null) {
                lazyBoardVo = SolverEngine.analyzeScreenshotBitmap(
                        finalBmp, stg, targetScoreNow, st.rotationDeg, st.userCalibration, st.customPalette, stages
                );
            }
            int matchedCellId = -1;
            SolverEngine.SimResult matchedSim = null;
            int candidateCount = 0;
            for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                SolverEngine.CellState beforeCs = st.cells[cid];
                if (beforeCs == null || !beforeCs.isEmptyPlaceable()) continue;
                SolverEngine.SimResult sim = SolverEngine.simulatePlaceCard(st.cells, playedCard, cid, prevAppScore);
                if (vo.detectedScore >= 0 && sim.finalScore != targetScoreNow) continue;

                SolverEngine.CellState expAfter = sim.newCells[cid];
                SolverEngine.CellState obsNow = lazyBoardVo.cells[cid];
                boolean cellMatchesScreen;
                if (expAfter.hasBlocks()) {
                    cellMatchesScreen = (obsNow != null && obsNow.hasBlocks() && obsNow.topColor() == expAfter.topColor());
                } else {
                    cellMatchesScreen = (sim.gainedScore > 0 && (obsNow == null || !obsNow.hasBlocks()));
                }
                if (cellMatchesScreen) {
                    matchedCellId = cid;
                    matchedSim = sim;
                    candidateCount++;
                }
            }
            if (candidateCount == 1 && matchedSim != null) {
                st.stateSeq++;
                st.cells = matchedSim.newCells;
                st.curScore = matchedSim.finalScore;
                List<String> subs = new ArrayList<>();
                subs.add("Пачка (" + SolverEngine.formatLayersPlain(playedCard) + ") -> Клетка #" + matchedCellId
                        + " | Счёт: " + prevAppScore + " -> " + st.curScore);
                st.enqueueLogEvent(
                        "move",
                        "АВТО-ШАГ",
                        "⏩ Автоучёт вашего хода (в Клетку #" + matchedCellId + "): <b>"
                                + prevAppScore + " → " + st.curScore + "</b>/" + stg.targetScore,
                        subs,
                        true,
                        screenId
                );
                return true;
            }
        }
        return false;
    }

    /**
     * Fast 36-point pixel comparison across top/bottom overlay regions.
     * On Android 14+ single-app MediaProjection, the OS excludes floating windows from uiBmp,
     * making uiBmp pixel-identical to cleanBmp — skipping duplicate *_ВИД.jpg cuts ZIP size in half!
     */
    private static boolean areBitmapsVisuallyIdentical(Bitmap a, Bitmap b) {
        if (a == null || b == null) return false;
        int w = a.getWidth(), h = a.getHeight();
        if (w != b.getWidth() || h != b.getHeight() || w < 16 || h < 16) return false;
        double[] ys = {0.06, 0.12, 0.19, 0.72, 0.80, 0.88};
        double[] xs = {0.15, 0.32, 0.50, 0.68, 0.85};
        for (double yf : ys) {
            int py = Math.min(h - 1, Math.max(0, (int) Math.round(yf * h)));
            for (double xf : xs) {
                int px = Math.min(w - 1, Math.max(0, (int) Math.round(xf * w)));
                int ca = a.getPixel(px, py);
                int cb = b.getPixel(px, py);
                if (Math.abs(((ca >> 16) & 0xFF) - ((cb >> 16) & 0xFF)) > 3
                        || Math.abs(((ca >> 8) & 0xFF) - ((cb >> 8) & 0xFF)) > 3
                        || Math.abs((ca & 0xFF) - (cb & 0xFF)) > 3) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Automatically detects when the player smashed 1 stack on the board with the Hammer (🔨 Молоток)
     * and then tapped «✋ Рука» (without needing «? Сверить»!).
     */
    private boolean tryAutoSyncHammerOnHandScan(
            AppState st,
            SolverEngine.VisionOutput stepBoardVo,
            Bitmap finalBmp,
            SolverEngine.StageCfg stg,
            Map<Integer, SolverEngine.StageCfg> stages,
            String screenId,
            String uiScreenId
    ) {
        if (st.cells == null || stepBoardVo == null || stg == null) return false;
        int newlyEmptyCid = -1;
        int newlyEmptyCount = 0;
        int newlyOccupiedCount = 0;
        for (SolverEngine.StageCellCfg sc : stg.cells) {
            int cid = sc.cellId;
            if (stepBoardVo.popupCovered != null && stepBoardVo.popupCovered[cid]) continue;
            SolverEngine.CellState appCs = st.cells[cid];
            SolverEngine.CellState obsCs = stepBoardVo.cells[cid];
            if (appCs == null || appCs.isLocked()) continue;
            boolean appOcc = appCs.hasBlocks();
            boolean obsOcc = obsCs != null && !obsCs.isLocked() && obsCs.hasBlocks();
            if (appOcc && !obsOcc && stepBoardVo.measuredHeightSlices[cid] <= 0.15f) {
                newlyEmptyCid = cid;
                newlyEmptyCount++;
            } else if (!appOcc && obsOcc) {
                newlyOccupiedCount++;
            }
        }
        if (newlyEmptyCount != 1 || newlyOccupiedCount != 0 || newlyEmptyCid <= 0) return false;

        // Confirm via full Causal Engine (H2: 💡 🔨 Молоток очистил #cid) so occlusion/popups never false-trigger!
        SolverEngine.BoardDiffResult hDiff = SolverEngine.computeOrMergeBoardDiffFromBitmap(
                finalBmp, st.cells, st.stageNo, st.curScore, st.rotationDeg,
                st.userCalibration, st.customPalette, stages, null,
                st.waits, st.lastPlan, st.causalHistory
        );
        syncRotationFromDiff(st, hDiff); // 1.0.68 (D68-1)
        if (hDiff == null || hDiff.diffs == null || hDiff.diffs.size() != 1) return false;
        SolverEngine.CellDiff d = hDiff.diffs.get(0);
        if (d.cellId != newlyEmptyCid || (d.gameLayers != null && !d.gameLayers.isEmpty())) return false;

        String clearedDesc = SolverEngine.formatLayersPlain(st.cells[newlyEmptyCid].layers);
        st.stateSeq++;
        st.cells[newlyEmptyCid].layers.clear();
        st.enqueueLogEvent(
                "move",
                "АВТО-МОЛОТОК",
                "🔨 Автоучёт бустера «Молоток»: очищена <b>Клетка #" + newlyEmptyCid + "</b> (" + clearedDesc + ")",
                null,
                true,
                screenId,
                uiScreenId
        );
        return true;
    }

    private void autoAdjustBottomStripIfCalibrated() {
        if (bottomParams != null && bottomStripContainer != null && windowManager != null) {
            int panelW = computePanelWidthPx();
            bottomParams.x = computePaneCenterX(panelW);
            bottomParams.y = computeIdealBottomStripY();
            try { windowManager.updateViewLayout(bottomStripContainer, bottomParams); } catch (Exception ignored) {}
        }
    }

    private void autoAdjustTopDockIfCalibrated() {
        if (topParams != null && rootContainer != null && windowManager != null) {
            int panelW = computePanelWidthPx();
            topParams.x = computePaneCenterX(panelW);
            topParams.y = computeIdealTopDockY();
            try { windowManager.updateViewLayout(rootContainer, topParams); } catch (Exception ignored) {}
        }
    }

    private int getChipDrawableId(int colour) {
        switch (colour) {
            case 1: return R.drawable.chip_1;
            case 2: return R.drawable.chip_2;
            case 3: return R.drawable.chip_3;
            case 4: return R.drawable.chip_4;
            case 5: return R.drawable.chip_5;
            case 6: return R.drawable.chip_6;
            case 7: return R.drawable.chip_7;
            case 8: return R.drawable.chip_8;
            default: return R.drawable.chip_1;
        }
    }

    private int getChipPillBg(int col) {
        switch (col) {
            case 1: return 0xEB991B1B;
            case 2: return 0xEB9A3412;
            case 3: return 0xEB854D0E;
            case 4: return 0xEB166534;
            case 5: return 0xEB115E59;
            case 6: return 0xEB1E40AF;
            case 7: return 0xEB4B5464;
            case 8: return 0xEB9D174D;
            default: return 0xEB334155;
        }
    }

    private int getChipPillBorder(int col) {
        switch (col) {
            case 1: return 0xFFFCA5A5;
            case 2: return 0xFFFDBA74;
            case 3: return 0xFFFDE047;
            case 4: return 0xFF86EFAC;
            case 5: return 0xFF5EEAD4;
            case 6: return 0xFF93C5FD;
            case 7: return 0xFFD8B4FE;
            case 8: return 0xFFF9A8D4;
            default: return 0xFF94A3B8;
        }
    }

    private void refreshOverlayUi() {
        try {
        } catch (Exception ignored) {}
        // 🔒 Страховка: если pending-запрос старше таймаута (цикл опроса мог погибнуть),
        // сбрасываем его, чтобы «АНАЛИЗ… ждём план» не висила вечно и кнопки не блокировались.
        if (AnalysisChannel.isPending()
                && System.currentTimeMillis() > AnalysisChannel.sentAt() + AnalysisChannel.TIMEOUT_MS) {
            AnalysisChannel.cancel();
            AppState st0 = AppState.get();
            if (st0 != null) {
                st0.enqueueLogEvent("save", "АНАЛИЗ",
                        "⚠ Анализ не ответил (таймаут) — оставлен локальный план", null, false);
                st0.hasPendingNativeUpdate = true;
            }
        }
        if (expandedCard == null || rootContainer == null) return;
        AppState st = AppState.get();
        ensureDefaultGeometry();
        Map<Integer, SolverEngine.StageCfg> map = SolverEngine.getStages(getApplicationContext());
        SolverEngine.StageCfg stg = map.get(st.stageNo);
        int target = stg != null ? stg.targetScore : 0;

        // 1. Collapsed vs Expanded visibility
        if (isCollapsed) {
            expandedCard.setVisibility(View.GONE);
            collapsedBubble.setVisibility(View.VISIBLE);
            if (bottomStripContainer != null) bottomStripContainer.setVisibility(View.GONE);
            if (arTargetsView != null) {
                arTargetsView.desiredVisibility = View.GONE;
                arTargetsView.setVisibility(View.GONE);
            }
            try { windowManager.updateViewLayout(rootContainer, topParams); } catch (Exception ignored) {}
            return;
        }

        collapsedBubble.setVisibility(View.GONE);
        expandedCard.setVisibility(View.VISIBLE);

        // 2. Header button labels & active states
        lblStage.setText("Эт." + st.stageNo + (st.rotationDeg != 0 ? ("·" + st.rotationDeg + "°") : ""));
        lblScore.setText(st.curScore + "/" + target);

        String arLabel = st.overlayDisplayMode == 0 ? "AR ⇄"
                : (st.overlayDisplayMode == 1 ? "AR•1 ⇄" : "Док ⇄");
        btnArMode.setText(arLabel);
        btnArMode.setBackground(roundedBg(
                st.overlayDisplayMode == 2 ? 0xFF334155 : 0xFF064E3B,
                st.overlayDisplayMode == 2 ? 0xFF94A3B8 : 0xFF34D399,
                1.1f, 7f));

        btnToggleBoard.setText(isBoardDrawerOpen ? "Поле ▲" : "Поле ▼");
        btnToggleBoard.setBackground(roundedBg(
                isBoardDrawerOpen ? 0xFF2563EB : 0xFF171F30,
                isBoardDrawerOpen ? 0xFF93C5FD : 0xFF64748B,
                isBoardDrawerOpen ? 1.5f : 1.1f, 7f));

        boolean hasDiffOpen = (st.pendingDiffResult != null);
        btnCheckBoard.setText(hasDiffOpen ? "? Сверить ▲" : "? Сверить");
        btnCheckBoard.setBackground(roundedBg(
                hasDiffOpen ? 0xFFB45309 : 0xFF7C2D12,
                hasDiffOpen ? 0xFFFDE047 : 0xFFFDBA74,
                hasDiffOpen ? 1.5f : 1.1f, 7f));

        btnLevelSession.setText(levelSessionActive ? "✓ Завершить" : "▶ Начать");
        btnLevelSession.setBackground(roundedBg(
                levelSessionActive ? 0xFF7F1D1D : 0xFF7C2D12,
                levelSessionActive ? 0xFFF87171 : 0xFFFDBA74,
                levelSessionActive ? 1.5f : 1.1f, 7f));

        // 3. Compact status / score-desync / reroll alert banner inside top header
        SolverEngine.SolvePlan plan = st.lastPlan;
        if (st.scoreMismatchWarning != null && !st.scoreMismatchWarning.isEmpty()) {
            lblCompactBanner.setText(st.scoreMismatchWarning);
            lblCompactBanner.setTextColor(0xFFFEF3C7);
            lblCompactBanner.setBackground(roundedBg(0xEE7C2D12, 0xFFFBBF24, 1.4f, 6f));
            lblCompactBanner.setVisibility(View.VISIBLE);
        } else if (plan != null && plan.recommendReroll && plan.rerollReason != null && !plan.rerollReason.isEmpty()) {
            boolean fatal = plan.deadlockStopAll || plan.finalEmptyCells == 0;
            String bannerTxt = plan.rerollReason;
            if (plan.hammerCellId > 0 && plan.hammerReasonRu != null && !plan.hammerReasonRu.isEmpty()) {
                bannerTxt = bannerTxt + "\n" + plan.hammerReasonRu;
            }
            lblCompactBanner.setText(bannerTxt);
            lblCompactBanner.setTextColor(0xFFFFF1F2);
            lblCompactBanner.setBackground(roundedBg(
                    fatal ? 0xEE7F1D1D : (plan.partialBeforeReroll ? 0xEE0F3D3E : 0xEE78350F),
                    fatal ? 0xFFF87171 : (plan.partialBeforeReroll ? 0xFFFDE047 : 0xFFFBBF24),
                    1.4f, 6f));
            lblCompactBanner.setVisibility(View.VISIBLE);
        } else if (plan != null && plan.hammerCellId > 0 && plan.hammerReasonRu != null && !plan.hammerReasonRu.isEmpty()) {
            lblCompactBanner.setText(plan.hammerReasonRu);
            lblCompactBanner.setTextColor(0xFFFAF5FF);
            lblCompactBanner.setBackground(roundedBg(0xEE3B0764, 0xFFC084FC, 1.3f, 6f));
            lblCompactBanner.setVisibility(View.VISIBLE);
        } else if (st.overlayDisplayMode == 1 && plan != null && !plan.steps.isEmpty()) {
            // In "AR Only" mode (no bottom strip), show a crisp 1-line summary right under the buttons!
            StringBuilder sb = new StringBuilder();
            String[] sp = {"", "ЛЕВ#1", "СР#2", "ПРАВ#3"};
            for (SolverEngine.StepMove sm : plan.steps) {
                if (sb.length() > 0) sb.append("  •  ");
                sb.append(sm.stepNum).append(") ").append(sp[sm.slotId]).append("→#").append(sm.targetCellId);
                if (sm.gainedScore > 0) sb.append("(+").append(sm.gainedScore).append(")");
            }
            lblCompactBanner.setText(sb.toString());
            lblCompactBanner.setTextColor(0xFFE0F2FE);
            lblCompactBanner.setBackground(roundedBg(0xDD0F172A, 0xFF38BDF8, 1.0f, 6f));
            lblCompactBanner.setVisibility(View.VISIBLE);
        } else {
            lblCompactBanner.setVisibility(View.GONE);
        }

        // 3b. Smart Stage & Pre-Deadlock Solver Mode Advisor Row
        if (modeAdviceRow != null) {
            SolverEngine.ModeAdvice ma = SolverEngine.computeSolverModeAdvice(
                    st.stageNo, st.cells, st.curScore, target, st.mode, plan, st.justScannedStage
            );
            final String sugM = (ma.suggestedMode != null) ? ma.suggestedMode : "";
            final String adviceKey = st.stageNo + ":" + sugM + ":" + (ma.urgent ? "1" : "0");
            if (!sugM.isEmpty() && !sugM.equals(st.mode) && !adviceKey.equals(st.dismissedModeAdviceKey)) {
                lblModeAdvice.setText(ma.suggestedModeReasonRu);
                lblModeAdvice.setTextColor(ma.urgent ? 0xFFFEF3C7 : 0xFFE0F2FE);
                modeAdviceRow.setBackground(roundedBg(
                        ma.urgent ? 0xEE5C2409 : 0xEE0F2A44,
                        ma.urgent ? 0xFFF59E0B : 0xFF38BDF8,
                        1.2f, 6f));
                btnApplyModeAdvice.setText("Вкл. " + ma.suggestedModeTitleRu);
                final int stgTarget = target;
                btnApplyModeAdvice.setOnClickListener(v -> {
                    runOnWorkerSafe("смена режима", () -> {
                        synchronized (st) {
                            st.mode = sugM;
                            st.dismissedModeAdviceKey = adviceKey;
                            if (st.cells != null) {
                                Map<Integer, List<SolverEngine.Layer>> waits2 = resolveWaitsFromTrafficOrScreen(st);
                                if (waits2 == null || waits2.isEmpty()) {
                                    // 1.0.88: пустая рука — пересчёт, заморозка и маркеры пропускаются целиком
                                } else {
                                long t0_2 = System.nanoTime();
                                final boolean hold2 = trioFrozenActive(); // 1.0.72: трио заморожено — план не заменяем
                                if (solveAllowed(st) && !hold2) st.lastSolveWaits = waits2; // 1.0.66 (п.3)
                                int emptyBtn = 0;
                                for (int cidB = 1; cidB <= SolverEngine.MAX_POS_COUNT; cidB++) {
                                    if (st.cells[cidB] != null && st.cells[cidB].isEmptyPlaceable()) emptyBtn++;
                                }
                                // 1.0.86: при <= 6 пустых клеток считаем как survival (как в автоплане)
                                String modeBtn = (st.mode != null && !"survival".equals(st.mode) && !"oracle".equals(st.mode) && emptyBtn <= 6) ? "survival" : st.mode;
                                st.lastPlan = (solveAllowed(st) && !hold2)
                                        ? SolverEngine.solveBestPlan(
                                        st.cells, waits2, st.curScore, stgTarget, modeBtn, st.stageNo, false,
                                        resolveFutureQueueFromTraffic(st)
                                ) : (hold2 ? st.lastPlan : null);
                                long ms2 = (System.nanoTime() - t0_2) / 1_000_000L;
                                if (solveAllowed(st) && !hold2 && st.lastPlan != null) {
                                    logPlanLine(st, modeBtn, lastWaitsSource, st.lastPlan, ms2);
                                    freezeTrioAtSolve(winSigNow(), "screen");
                                    captureMarkerSnap(st.lastPlan, "screen", winSigNow());
                                }
                                }
                            }
                            st.hasPendingNativeUpdate = true;
                        }
                        mainHandler.post(() -> {
                            Toast.makeText(
                                    CaptureOverlayService.this,
                                    "✓ Режим: " + ma.suggestedModeTitleRu + " — ход пересчитан!",
                                    Toast.LENGTH_SHORT
                            ).show();
                            refreshOverlayUi();
                            MainActivity.notifyNativeStateUpdated();
                        });
                    });
                });
                btnDismissModeAdvice.setOnClickListener(v -> {
                    st.dismissedModeAdviceKey = adviceKey;
                    refreshOverlayUi();
                });
                modeAdviceRow.setVisibility(View.VISIBLE);
            } else {
                modeAdviceRow.setVisibility(View.GONE);
            }
        }

        // 4. Populate Horizontal 3-Stack Strip (either in Bottom Valley [mode 0] or Top Dock [mode 2])
        int panelW = computePanelWidthPx();
        if (expandedCard != null) {
            FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) expandedCard.getLayoutParams();
            if (clp != null && clp.width != panelW) {
                clp.width = panelW;
                expandedCard.setLayoutParams(clp);
            }
        }
        if (st.overlayDisplayMode == 0) {
            topDockedStripHolder.removeAllViews();
            topDockedStripHolder.setVisibility(View.GONE);
            if (bottomStripContainer != null) {
                populateThreeStackStrip(bottomStripContainer, panelW, true);
                bottomStripContainer.setVisibility(View.VISIBLE);
                if (!userMovedBottom && bottomParams != null) {
                    bottomParams.x = computePaneCenterX(panelW);
                    bottomParams.y = computeIdealBottomStripY();
                }
                try { windowManager.updateViewLayout(bottomStripContainer, bottomParams); } catch (Exception ignored) {}
                if (!userMovedBottom) {
                    bottomStripContainer.post(() -> {
                        if (bottomStripContainer == null || bottomParams == null || windowManager == null || userMovedBottom) return;
                        int idealY = computeIdealBottomStripY();
                        if (Math.abs(bottomParams.y - idealY) > dp(2)) {
                            bottomParams.y = idealY;
                            try { windowManager.updateViewLayout(bottomStripContainer, bottomParams); } catch (Exception ignored) {}
                        }
                    });
                }
            }
        } else if (st.overlayDisplayMode == 2) {
            if (bottomStripContainer != null) bottomStripContainer.setVisibility(View.GONE);
            topDockedStripHolder.removeAllViews();
            populateThreeStackStrip(topDockedStripHolder, panelW - dp(12), false);
            topDockedStripHolder.setVisibility(View.VISIBLE);
        } else {
            if (bottomStripContainer != null) bottomStripContainer.setVisibility(View.GONE);
            topDockedStripHolder.removeAllViews();
            topDockedStripHolder.setVisibility(View.GONE);
        }

        // 5. Populate Collapsible Drawers: [Поле ▲] and/or [? Сверить ▲]
        rebuildDrawersUi(st);

        // 6. Refresh Pass-Through AR Targets Canvas (never show AR highlights while «? Сверить» drawer is open!)
        if (arTargetsView != null) {
            boolean needAr = (st.overlayDisplayMode == 0 || st.overlayDisplayMode == 1) && (st.pendingDiffResult == null);
            arTargetsView.desiredVisibility = needAr ? View.VISIBLE : View.GONE;
            arTargetsView.setVisibility(arTargetsView.desiredVisibility);
            arTargetsView.invalidate();
        }

        try { windowManager.updateViewLayout(rootContainer, topParams); } catch (Exception ignored) {}
    }

    /**
     * Renders the 3-card horizontal strip with FULL stack layer contents (icons + ×counts + text▲)
     * and the 1-tap [А ⇄ Б] card ordering switch!
     */
    /** 1.0.68 (D68-2/3): клетки, которых касается трафик (placeLog + placedHands). */
    private static java.util.Set<Integer> trafficKnownCellIds() {
        java.util.Set<Integer> known = new java.util.HashSet<>();
        for (TrafficState.PlaceLogEntry pe : TrafficState.snapshotPlaceLog()) {
            if (pe != null && pe.cellId >= 1) known.add(pe.cellId);
        }
        for (TrafficState.HandEntry he : TrafficState.placedHands.values()) {
            if (he != null && he.cellId >= 1) known.add(he.cellId);
        }
        return known;
    }

    private static int sumScanLayers(List<SolverEngine.Layer> ls) {
        int s = 0;
        if (ls != null) for (SolverEngine.Layer l : ls) s += l.count;
        return s;
    }

    /** 1.0.68 (D68-2): скан-значение клетки на момент предыдущего скана (стабильность). */
    private static final class ScanSnap {
        final long tMs;
        final int move;
        final List<SolverEngine.Layer> layers;
        ScanSnap(long tMs, int move, List<SolverEngine.Layer> layers) {
            this.tMs = tMs; this.move = move; this.layers = layers;
        }
    }
    private final Map<Integer, ScanSnap> scanSnaps = new HashMap<>();
    private int scanSnapStage = -1;

    /**
     * 1.0.68 (D68-2): страж от флип-флопа скана. Для клеток, которых не касался трафик:
     * изменение занятости или |Δсумма count| > 2 за < 10 с без хода трафика → клетка не применяется
     * (selected=false) и одна WARN-строка. Трафик-клетки не трогаем.
     */
    private void applyScanStabilityGuard(AppState st, SolverEngine.BoardDiffResult d) {
        if (d == null || d.invalidFrame || st.cells == null) return;
        if (scanSnapStage != st.stageNo) { scanSnaps.clear(); scanSnapStage = st.stageNo; }
        long now = System.currentTimeMillis();
        int move = TrafficState.moveCounter;
        java.util.Set<Integer> traffic = trafficKnownCellIds();
        Map<Integer, SolverEngine.CellDiff> diffByCid = new HashMap<>();
        if (d.diffs != null) for (SolverEngine.CellDiff cd : d.diffs) diffByCid.put(cd.cellId, cd);
        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT && cid < st.cells.length; cid++) {
            SolverEngine.CellState cs = st.cells[cid];
            if (cs == null || cs.exist != 1 || traffic.contains(cid)) continue;
            SolverEngine.CellDiff cd = diffByCid.get(cid);
            List<SolverEngine.Layer> nowL = (cd != null && cd.gameLayers != null) ? cd.gameLayers : cs.layers;
            ScanSnap prev = scanSnaps.get(cid);
            if (prev != null && now - prev.tMs < 10000 && prev.move == move) {
                boolean occChanged = prev.layers.isEmpty() != nowL.isEmpty();
                int ps = sumScanLayers(prev.layers), ns = sumScanLayers(nowL);
                if (occChanged || Math.abs(ps - ns) > 2) {
                    st.enqueueLogEvent("cv", "СВЕРКА", "⚠ scan нестабилен cell=" + cid
                            + " prev=" + SolverEngine.formatLayersPlain(prev.layers)
                            + " now=" + SolverEngine.formatLayersPlain(nowL)
                            + (cd != null ? " → не применять" : ""), null, false);
                    if (cd != null) cd.selected = false;
                    continue; // снимок не обновляем: сравниваем с последним стабильным
                }
            }
            scanSnaps.put(cid, new ScanSnap(now, move, new ArrayList<>(nowL)));
        }
    }

    /**
     * 1.0.68 (D68-1): ротация, которую детектировал дифф (6-угловой pre-scan), авторитетна.
     * Расхождение с st.rotationDeg → st.rotationDeg = детект, геометрия инвалидируется (detect в новой ротации),
     * lastPlan сбрасывается, одна строка лога. Невалидный кадр не трогаем.
     */
    private void syncRotationFromDiff(AppState st, SolverEngine.BoardDiffResult d) {
        if (d == null || d.invalidFrame) return;
        int det = ((d.rotationDeg % 360) + 360) % 360;
        if (det == st.rotationDeg) return;
        // 1.0.78 fix5: автосмена угла отключена — не перезаписываем st.rotationDeg и не сбрасываем
        // screenGeo / lastPlan / markerSnap / scanSnaps (отчёты 161944, 170656).
        st.enqueueLogEvent("cv", "СВЕРКА", "rotation ignored: " + st.rotationDeg + "->" + det, null, false);
    }

    private void populateThreeStackStrip(LinearLayout host, int targetWidthPx, boolean attachDragToHeader) {
        host.removeAllViews();
        AppState st = AppState.get();
        // 1.0.67 (D67-2б): шаги, бейджи и подсказки целей панели — только при активной сессии,
        // калиброванной с экрана геометрии и наличии lastSolveWaits; карточки руки без них остаются
        SolverEngine.ScreenBoardGeometry panelGeo = st.screenGeo;
        boolean trafficCommittedPanel = TrafficState.passId > 0
                && st.stageNo >= 1
                && TrafficState.passId == st.stageNo + 1000
                && "commit".equals(lastReplayOutcome)
                && !TrafficState.incomplete;
        boolean panelStepsOk = st.sessionActive && st.lastSolveWaits != null
                && ((panelGeo != null && panelGeo.calibratedFromScreen && panelGeo.rotationDeg == st.rotationDeg)
                    || trafficCommittedPanel);
        SolverEngine.SolvePlan plan = panelStepsOk ? st.lastPlan : null;

        // Micro header bar above the 3 cards: brief status on left + [А ⇄ Б] order toggle on right
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
                targetWidthPx - dp(10), LinearLayout.LayoutParams.WRAP_CONTENT);
        tbLp.bottomMargin = dp(3);
        topBar.setLayoutParams(tbLp);

        TextView lblMini = new TextView(this);
        setScaledTextDp(lblMini, 9.2f);
        lblMini.setTypeface(Typeface.DEFAULT_BOLD);
        lblMini.setTextColor(0xFFCBD5E1);
        lblMini.setSingleLine(true);
        lblMini.setEllipsize(TextUtils.TruncateAt.END);
        boolean rerollOk = SolverEngine.boosterTipsAllowed(AppState.get() != null ? AppState.get().boostRefresh : -1);
        if (AnalysisChannel.isPending()) {
            lblMini.setText("🧠 АНАЛИЗ… ждём план");
            lblMini.setTextColor(0xFF67E8F9);
        } else if (plan != null && plan.deadlockStopAll) {
            lblMini.setText("🛑 СТОП! НЕ СТАВЬТЕ ПАЧКИ"
                    + (rerollOk ? " — жмите 🔄" : "")
                    + (plan.hammerCellId > 0 ? (" или 🔨 #" + plan.hammerCellId) : (rerollOk ? " Перемешать" : "")));
            lblMini.setTextColor(0xFFFCA5A5);
        } else if (plan != null && plan.partialBeforeReroll && !plan.steps.isEmpty()) {
            lblMini.setText("💡 ТОЛЬКО Шаг 1–" + plan.steps.size() + " (+" + plan.totalGainedScore
                    + ", пусто " + plan.finalEmptyCells + ")"
                    + (rerollOk ? " → ЗАТЕМ 🔄 и ✋ Рука!" : " → 🔄 недоступен!"));
            lblMini.setTextColor(0xFFFDE047);
        } else if (plan != null && !plan.steps.isEmpty()
                && plan.hammerCellId > 0 && plan.finalEmptyCells <= 2) {
            lblMini.setText("⚠ Пусто " + plan.finalEmptyCells + "! Лучше 🔨 #" + plan.hammerCellId
                    + ((plan.recommendReroll && rerollOk) ? " или 🔄" : "")
                    + " · Итог " + plan.finalScore);
            lblMini.setTextColor(0xFFE9D5FF);
        } else if (plan != null && !plan.steps.isEmpty() && plan.finalEmptyCells <= 2) {
            // Раннее предупреждение (лог222522): при Пусто1-2 обычные планы вели к смерти поля.
            lblMini.setText("⚠ Пусто " + plan.finalEmptyCells + "! Береги пустые клетки"
                    + (rerollOk ? " · держи 🔄" : "")
                    + " · Итог " + plan.finalScore);
            lblMini.setTextColor(0xFFFDE047);
        } else if (plan != null && !plan.steps.isEmpty() && plan.recommendReroll) {
            lblMini.setText("⚠ Тупик (пусто " + plan.finalEmptyCells + ")! "
                    + (rerollOk ? "Совет: 🔄 Перемешать" : "бустеров нет")
                    + (plan.hammerCellId > 0 ? (" или 🔨#" + plan.hammerCellId) : "")
                    + " · Итог " + plan.finalScore);
            lblMini.setTextColor(0xFFFDE047);
        } else if (plan != null && !plan.steps.isEmpty()) {
            lblMini.setText("⠿ Итог " + plan.finalScore + " (+" + plan.totalGainedScore
                    + ") · Пусто " + plan.finalEmptyCells + " · Сл.рука " + Math.round(plan.mergeProbNextHand) + "%");
        } else {
            lblMini.setText("⠿ Стопки руки: нажмите «✋ Рука» (или «⏩ Шаг+Рука»)");
        }
        // 🎲 Шанс прохождения (%) — ОТКЛЮЧЕНО по запросу (предсказание прохождения уровня).
        // if (st.lastPassProbPct >= 0) {
        //     lblMini.setText(lblMini.getText() + " · 🎲 " + st.lastPassProbPct + "%");
        // }
        LinearLayout.LayoutParams lmLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(lblMini, lmLp);

        String orderTxt = st.overlayStripSortByStep ? "Б: по шагам 1→3 ⇄" : "А: над стопкой ⇄";
        Button btnOrder = makeSmallBtn(
                orderTxt,
                st.overlayStripSortByStep ? 0xFF0C4A6E : 0xFF064E3B,
                st.overlayStripSortByStep ? 0xFF38BDF8 : 0xFF34D399,
                8.8f, 5, 2
        );
        btnOrder.setOnClickListener(v -> {
            st.overlayStripSortByStep = !st.overlayStripSortByStep;
            saveOverlayPrefs(st);
            refreshOverlayUi();
        });
        topBar.addView(btnOrder);
        if (attachDragToHeader && bottomStripContainer != null && bottomParams != null) {
            attachWindowDragListener(lblMini, bottomStripContainer, bottomParams, false, false);
        }
        host.addView(topBar);

        // Map slotId (1..3) -> assigned StepMove (if any)
        Map<Integer, SolverEngine.StepMove> slotMoveMap = new HashMap<>();
        if (plan != null && plan.steps != null) {
            for (SolverEngine.StepMove sm : plan.steps) {
                slotMoveMap.put(sm.slotId, sm);
            }
        }

        // Determine display order of the 3 slots:
        // Mode A (default): [1, 2, 3] strictly over Left, Middle, Right physical stacks!
        // Mode B: ordered by Step 1 -> Step 2 -> Step 3!
        int[] slotOrder = new int[]{1, 2, 3};
        if (st.overlayStripSortByStep && plan != null && plan.steps != null && !plan.steps.isEmpty()) {
            List<Integer> ord = new ArrayList<>(3);
            for (SolverEngine.StepMove sm : plan.steps) {
                if (sm.slotId >= 1 && sm.slotId <= 3 && !ord.contains(sm.slotId)) {
                    ord.add(sm.slotId);
                }
            }
            for (int sid = 1; sid <= 3; sid++) {
                if (!ord.contains(sid)) ord.add(sid);
            }
            for (int i = 0; i < 3; i++) slotOrder[i] = ord.get(i);
        }

        // 1.0.67 (D67-2а): карточки — только из waits последнего solve; без solve или вне сессии — пусто (фантомов нет)
        Map<Integer, List<SolverEngine.Layer>> panelWaits = new HashMap<>();
        if (st.sessionActive && st.lastSolveWaits != null) panelWaits = st.lastSolveWaits;
        int rowW = Math.max(sdp(180), targetWidthPx - dp(10));
        LinearLayout cardsRow = new LinearLayout(this);
        cardsRow.setOrientation(LinearLayout.HORIZONTAL);
        cardsRow.setLayoutParams(new LinearLayout.LayoutParams(
                rowW, LinearLayout.LayoutParams.WRAP_CONTENT));

        int activeSlotsCount = 0;
        for (int sid = 1; sid <= 3; sid++) {
            SolverEngine.StepMove smChk = slotMoveMap.get(sid);
            List<SolverEngine.Layer> lChk = (smChk != null && smChk.cardLayers != null && !smChk.cardLayers.isEmpty())
                    ? smChk.cardLayers : panelWaits.get(sid);
            if (lChk != null && !lChk.isEmpty()) activeSlotsCount++;
        }
        boolean centerCompactTray = (activeSlotsCount == 1 || activeSlotsCount == 2);
        if (centerCompactTray) {
            cardsRow.setGravity(Gravity.CENTER_HORIZONTAL);
        }
        int oneThirdCardW = Math.max(sdp(82), (rowW - 2 * sdp(3)) / 3);

        String[] shortSlotNames = {"", "ЛЕВ #1", "СР #2", "ПРАВ #3"};
        boolean fatalDeadlock = plan != null && (plan.deadlockStopAll || (plan.recommendReroll && plan.finalEmptyCells == 0));
        boolean rerollOkCard = SolverEngine.boosterTipsAllowed(AppState.get() != null ? AppState.get().boostRefresh : -1);
        int renderedCards = 0;

        // Прогноз следующей руки + результат сверки (совпал ли прогноз) для отметок на карточках.
        List<List<SolverEngine.Layer>> predHand = SolverEngine.getLastNextHandPredicted();
        boolean[] predMatch = SolverEngine.getLastPredSlotMatch();
        int[] predIdxForSlot = new int[]{-1, -1, -1};
        if (predHand != null && predHand.size() == 3) {
            boolean[] usedPred = new boolean[3];
            for (int pass = 0; pass < 2; pass++) {
                for (int sidP = 1; sidP <= 3; sidP++) {
                    if (predIdxForSlot[sidP - 1] >= 0) continue;
                    int bestJ = -1, bestSc = -1;
                    for (int j = 0; j < 3; j++) {
                        if (usedPred[j]) continue;
                        int sc = layerOverlap(panelWaits.get(sidP), predHand.get(j));
                        if (sc > bestSc) { bestSc = sc; bestJ = j; }
                    }
                    if (bestJ >= 0 && (bestSc > 0 || pass == 1)) {
                        usedPred[bestJ] = true;
                        predIdxForSlot[sidP - 1] = bestJ;
                    }
                }
            }
        }

        for (int idx = 0; idx < 3; idx++) {
            int sid = slotOrder[idx];
            SolverEngine.StepMove sm = slotMoveMap.get(sid);
            List<SolverEngine.Layer> layers = (sm != null && sm.cardLayers != null && !sm.cardLayers.isEmpty())
                    ? sm.cardLayers : panelWaits.get(sid);
            boolean hasCardChips = layers != null && !layers.isEmpty();
            // 1.0.66 (п.3): карточки только для существующих слотов с слоями (без фантомного ЖДЁТ/ПУСТО)
            if (!hasCardChips) {
                continue;
            }

            int stepNo = (sm != null) ? sm.stepNum : 0; // бейдж: исходный номер слота руки (F1)
            // F1: цвет/жирность карты — по индексу в ОСТАВШЕМСЯ списке шагов плана (не по stepNum)
            int colorOrd = 0;
            if (sm != null && plan != null && plan.steps != null) {
                int k = plan.steps.indexOf(sm);
                colorOrd = k >= 0 ? k + 1 : 0;
            }
            boolean holdForBooster = hasCardChips && sm == null && plan != null
                    && (plan.deadlockStopAll || plan.partialBeforeReroll);
            int cardBg, cardBd, badgeBg;
            if (holdForBooster || (fatalDeadlock && stepNo > 0)) {
                cardBg = 0xEE450A0A; cardBd = 0xFFF87171; badgeBg = 0xFFB91C1C;
            } else if (colorOrd == 1) {
                cardBg = 0xEE063E2E; cardBd = 0xFF34D399; badgeBg = 0xFF059669;
            } else if (colorOrd == 2) {
                cardBg = 0xEE0C2E47; cardBd = 0xFF38BDF8; badgeBg = 0xFF0284C7;
            } else if (colorOrd == 3) {
                cardBg = 0xEE3B2506; cardBd = 0xFFF59E0B; badgeBg = 0xFFB45309;
            } else {
                cardBg = 0xEE1E293B; cardBd = 0xFF475569; badgeBg = 0xFF334155;
            }

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(sdp(4), sdp(3), sdp(4), sdp(3));
            card.setBackground(roundedBg(cardBg, cardBd, (colorOrd == 1 || holdForBooster) ? 1.8f : 1.2f, 8f));
            LinearLayout.LayoutParams cLp = centerCompactTray
                    ? new LinearLayout.LayoutParams(oneThirdCardW, LinearLayout.LayoutParams.WRAP_CONTENT)
                    : new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (renderedCards > 0) cLp.leftMargin = sdp(3);
            card.setLayoutParams(cLp);
            renderedCards++;

            // Card Line 1: [ШАГ N / ⛔ СТОП / ПУСТО] + ЛЕВ #1 / СР #2 / ПРАВ #3
            LinearLayout line1 = new LinearLayout(this);
            line1.setOrientation(LinearLayout.HORIZONTAL);
            line1.setGravity(Gravity.CENTER_VERTICAL);

            TextView stepBadge = new TextView(this);
            stepBadge.setText(stepNo > 0 ? ("ШАГ " + stepNo) : (holdForBooster ? "⛔ СТОП" : (hasCardChips ? "ЖДЁТ" : "ПУСТО")));
            stepBadge.setTextColor(Color.WHITE);
            setScaledTextDp(stepBadge, 8.9f);
            stepBadge.setTypeface(Typeface.DEFAULT_BOLD);
            stepBadge.setPadding(sdp(4), sdp(1), sdp(4), sdp(1));
            stepBadge.setBackground(roundedBg(badgeBg, 0xAAFFFFFF, 0.8f, 4f));
            line1.addView(stepBadge);

            TextView slotTv = new TextView(this);
            slotTv.setText(shortSlotNames[sid]);
            slotTv.setTextColor(0xFFE2E8F0);
            setScaledTextDp(slotTv, 8.7f);
            slotTv.setTypeface(Typeface.DEFAULT_BOLD);
            slotTv.setPadding(sdp(4), 0, 0, 0);
            slotTv.setSingleLine(true);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            line1.addView(slotTv, slp);
            if (predMatch != null && sid >= 1 && sid <= 3) {
                ImageView markIc = new ImageView(this);
                markIc.setImageResource(predMatch[sid - 1] ? R.drawable.ic_pred_ok : R.drawable.ic_pred_bad);
                LinearLayout.LayoutParams mkLp = new LinearLayout.LayoutParams(sdp(13), sdp(13));
                mkLp.leftMargin = sdp(2);
                line1.addView(markIc, mkLp);
            }
            card.addView(line1);

            // Card Line 2: Top chip icon + "→ в #16 (+10)" or booster stop instruction
            LinearLayout line2 = new LinearLayout(this);
            line2.setOrientation(LinearLayout.HORIZONTAL);
            line2.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams l2Lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            l2Lp.topMargin = sdp(2);
            line2.setLayoutParams(l2Lp);

            if (hasCardChips) {
                int topCol = layers.get(layers.size() - 1).colour;
                ImageView topIc = new ImageView(this);
                topIc.setImageResource(getChipDrawableId(topCol));
                LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(sdp(17), sdp(15));
                icLp.rightMargin = sdp(3);
                line2.addView(topIc, icLp);
            }

            TextView targetTv = new TextView(this);
            targetTv.setSingleLine(true);
            targetTv.setEllipsize(TextUtils.TruncateAt.END);
            targetTv.setTypeface(Typeface.DEFAULT_BOLD);
            setScaledTextDp(targetTv, 9.8f);
            if (sm != null) {
                String gain = sm.gainedScore > 0 ? (" (+" + sm.gainedScore + ")") : "";
                targetTv.setText("→ в #" + sm.targetCellId + gain);
                targetTv.setTextColor(fatalDeadlock ? 0xFFFCA5A5 : 0xFFFDE047);
            } else if (holdForBooster) {
                if (plan.partialBeforeReroll) {
                    targetTv.setText(rerollOkCard ? ("после Ш" + plan.steps.size() + " → 🔄")
                            : ("после Ш" + plan.steps.size() + " → СТОП"));
                } else {
                    if (plan.hammerCellId > 0) {
                        targetTv.setText(rerollOkCard ? ("жми 🔄 / 🔨#" + plan.hammerCellId) : ("жми 🔨#" + plan.hammerCellId));
                    } else {
                        targetTv.setText(rerollOkCard ? "жми 🔄 Перемеш." : "бустеров нет");
                    }
                }
                targetTv.setTextColor(0xFFFCA5A5);
            } else {
                targetTv.setText("нет хода");
                targetTv.setTextColor(0xFF94A3B8);
            }
            line2.addView(targetTv);
            card.addView(line2);

            // Card Line 3: Full Stack Layer Contents Shelf (icons + ×counts + text chain with ▲ top!)
            LinearLayout shelf = new LinearLayout(this);
            shelf.setOrientation(LinearLayout.VERTICAL);
            shelf.setPadding(sdp(3), sdp(2), sdp(3), sdp(2));
            shelf.setBackground(roundedBg(0xD8090E1A, 0xFF334155, 0.8f, 5f));
            LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            shLp.topMargin = sdp(2);
            shelf.setLayoutParams(shLp);

            if (layers != null && !layers.isEmpty()) {
                HorizontalScrollView hsv = new HorizontalScrollView(this);
                hsv.setHorizontalScrollBarEnabled(false);
                LinearLayout pillsRow = new LinearLayout(this);
                pillsRow.setOrientation(LinearLayout.HORIZONTAL);
                pillsRow.setGravity(Gravity.CENTER_VERTICAL);

                for (int li = 0; li < layers.size(); li++) {
                    SolverEngine.Layer lay = layers.get(li);
                    boolean isTop = (li == layers.size() - 1);
                    if (li > 0) {
                        TextView arr = new TextView(this);
                        arr.setText("→");
                        arr.setTextColor(0xFF94A3B8);
                        setScaledTextDp(arr, 7.8f);
                        arr.setPadding(sdp(1), 0, sdp(1), 0);
                        pillsRow.addView(arr);
                    }
                    LinearLayout pill = new LinearLayout(this);
                    pill.setOrientation(LinearLayout.HORIZONTAL);
                    pill.setGravity(Gravity.CENTER_VERTICAL);
                    pill.setPadding(sdp(3.5f), sdp(2), sdp(4), sdp(2));
                    pill.setBackground(roundedBg(
                            getChipPillBg(lay.colour),
                            isTop ? 0xFFFFFFFF : getChipPillBorder(lay.colour),
                            isTop ? 1.2f : 0.8f, 4f));

                    ImageView lic = new ImageView(this);
                    lic.setImageResource(getChipDrawableId(lay.colour));
                    LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(sdp(17), sdp(15));
                    llp.rightMargin = sdp(2);
                    pill.addView(lic, llp);

                    TextView cntTv = new TextView(this);
                    cntTv.setText("×" + lay.count);
                    cntTv.setTextColor(Color.WHITE);
                    setScaledTextDp(cntTv, 10.5f);
                    cntTv.setTypeface(Typeface.DEFAULT_BOLD);
                    pill.addView(cntTv);
                    pillsRow.addView(pill);
                }
                hsv.addView(pillsRow);
                shelf.addView(hsv);

            }

            // Прогноз на ЭТУ стопку: значки как в пилюлях выше + мелкая надпись «прогноз»
            // вместо текстовой подписи. Если рука в таблице новая — «прогноз —».
            LinearLayout predLine = new LinearLayout(this);
            predLine.setOrientation(LinearLayout.HORIZONTAL);
            predLine.setGravity(Gravity.CENTER_VERTICAL);
            predLine.setPadding(0, sdp(1), 0, 0);
            List<SolverEngine.Layer> predStack = (predHand != null && predIdxForSlot[sid - 1] >= 0)
                    ? predHand.get(predIdxForSlot[sid - 1]) : null;
            if (predStack != null && !predStack.isEmpty()) {
                for (SolverEngine.Layer lay : predStack) {
                    if (lay == null) continue;
                    LinearLayout pill = new LinearLayout(this);
                    pill.setOrientation(LinearLayout.HORIZONTAL);
                    pill.setGravity(Gravity.CENTER_VERTICAL);
                    pill.setPadding(sdp(2), sdp(0.5f), sdp(2.5f), sdp(0.5f));
                    pill.setBackground(roundedBg(getChipPillBg(lay.colour), getChipPillBorder(lay.colour), 0.8f, 4f));
                    ImageView pic = new ImageView(this);
                    pic.setImageResource(getChipDrawableId(lay.colour));
                    LinearLayout.LayoutParams picLp = new LinearLayout.LayoutParams(sdp(14), sdp(12.5f));
                    picLp.rightMargin = sdp(1.5f);
                    pill.addView(pic, picLp);
                    TextView pcN = new TextView(this);
                    pcN.setText("×" + lay.count);
                    pcN.setTextColor(Color.WHITE);
                    setScaledTextDp(pcN, 9.5f);
                    pcN.setTypeface(Typeface.DEFAULT_BOLD);
                    pill.addView(pcN);
                    LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    plp.rightMargin = sdp(1.5f);
                    predLine.addView(pill, plp);
                }
                TextView plbl = new TextView(this);
                // «≈» — прогноз по похожей руке (не точный), сверка на него НЕ распространяется.
                plbl.setText(SolverEngine.getLastPredIsNear() ? "прогноз ≈" : "прогноз");
                plbl.setTextColor(0xFF64748B);
                setScaledTextDp(plbl, 9f);
                plbl.setTypeface(Typeface.DEFAULT_BOLD);
                predLine.addView(plbl);
            } else {
                TextView pnone = new TextView(this);
                pnone.setText("прогноз —");
                pnone.setTextColor(0xFF475569);
                setScaledTextDp(pnone, 9f);
                predLine.addView(pnone);
            }
                // аудит UI: увеличенные чипы прогноза не должны вылезать за карточку —
                // тот же HorizontalScrollView, что у pillsRow основного ряда
                HorizontalScrollView predHsv = new HorizontalScrollView(this);
                predHsv.setHorizontalScrollBarEnabled(false);
                predHsv.addView(predLine);
                shelf.addView(predHsv);
            card.addView(shelf);
            cardsRow.addView(card);
        }

        host.addView(cardsRow);

    }

    /** Пересечение слоёв двух стопок (для сопоставления прогноза со стопками). */
    private static int layerOverlap(List<SolverEngine.Layer> a, List<SolverEngine.Layer> b) {
        if (a == null || b == null) return 0;
        boolean[] used = new boolean[b.size()];
        int sc = 0;
        for (SolverEngine.Layer la : a) {
            if (la == null) continue;
            for (int i = 0; i < b.size(); i++) {
                if (used[i] || b.get(i) == null) continue;
                if (b.get(i).colour == la.colour && b.get(i).count == la.count) {
                    used[i] = true;
                    sc++;
                    break;
                }
            }
        }
        return sc;
    }

    /**
     * Builds the collapsible drawers inside Top Dock supporting ALL 3 open combinations cleanly:
     * - Only [Поле ▲] open
     * - Only [? Сверить ▲] open
     * - BOTH [Поле ▲] AND [? Сверить ▲] open side-by-side!
     */
    private void rebuildDrawersUi(final AppState st) {
        drawerContainer.removeAllViews();
        final SolverEngine.BoardDiffResult pdr = st.pendingDiffResult;
        boolean showBoard = isBoardDrawerOpen;
        boolean showDiff = (pdr != null);

        if (!showBoard && !showDiff) {
            drawerContainer.setVisibility(View.GONE);
            return;
        }
        drawerContainer.setVisibility(View.VISIBLE);

        if (showBoard && showDiff) {
            // Side-by-side 2-column layout (Panel 4 of approved mockup!)
            LinearLayout sideRow = new LinearLayout(this);
            sideRow.setOrientation(LinearLayout.HORIZONTAL);

            LinearLayout leftCol = buildDiffDrawerBox(st, pdr, true);
            LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.06f);
            sideRow.addView(leftCol, lLp);

            LinearLayout rightCol = buildBoardDrawerBox(st, true);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.94f);
            rLp.leftMargin = dp(4);
            sideRow.addView(rightCol, rLp);

            drawerContainer.addView(sideRow);
        } else if (showBoard) {
            drawerContainer.addView(buildBoardDrawerBox(st, false));
        } else {
            drawerContainer.addView(buildDiffDrawerBox(st, pdr, false));
        }
    }

    private LinearLayout buildBoardDrawerBox(final AppState st, final boolean compactSideBySide) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(6), dp(5), dp(6), dp(6));
        box.setBackground(roundedBg(0xF40F172A, 0xFF60A5FA, 1.4f, 10f));

        TextView title = new TextView(this);
        title.setText(compactSideBySide
                ? "Поле решалки (тап = слои)"
                : "Основное поле решалки (Этап " + st.stageNo + " • тап по клетке = слои)");
        title.setTextColor(0xFFBFDBFE);
        setScaledTextDp(title, compactSideBySide ? 9.2f : 10.2f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        final TextView inspectorTv = new TextView(this);
        inspectorTv.setTextColor(0xFFE2E8F0);
        setScaledTextDp(inspectorTv, compactSideBySide ? 8.6f : 9.4f);

        MiniHexOverlayView hexView = new MiniHexOverlayView(this);
        hexView.setBackground(roundedBg(0xFF0B1120, 0xFF334155, 1.0f, 8f));

        // Pick default inspected cell if none chosen yet
        if (st.inspectedOverlayCellId <= 0 && st.cells != null) {
            for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                if (st.cells[cid] != null && st.cells[cid].exist == 1 && st.cells[cid].hasBlocks()) {
                    st.inspectedOverlayCellId = cid;
                    break;
                }
            }
        }
        updateCellInspectorText(st, inspectorTv, compactSideBySide);
        hexView.setOnCellTapListener(cid -> updateCellInspectorText(st, inspectorTv, compactSideBySide));

        if (compactSideBySide) {
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(126));
            hLp.topMargin = dp(4);
            box.addView(hexView, hLp);

            inspectorTv.setPadding(dp(4), dp(3), dp(4), dp(2));
            box.addView(inspectorTv);
        } else {
            LinearLayout midRow = new LinearLayout(this);
            midRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            mrLp.topMargin = dp(4);
            midRow.setLayoutParams(mrLp);

            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(0, dp(126), 1.28f);
            midRow.addView(hexView, hLp);

            LinearLayout inspCard = new LinearLayout(this);
            inspCard.setOrientation(LinearLayout.VERTICAL);
            inspCard.setPadding(dp(6), dp(5), dp(6), dp(5));
            inspCard.setBackground(roundedBg(0xFF171F30, 0xFF475569, 1.0f, 8f));
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.92f);
            icLp.leftMargin = dp(5);
            inspCard.setLayoutParams(icLp);

            inspCard.addView(inspectorTv);

            Button btnEditCell = makeSmallBtn("✎ Изм. клетку", 0xFF1E40AF, 0xFF93C5FD, 9.5f, 5, 3);
            LinearLayout.LayoutParams ecLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            ecLp.topMargin = dp(5);
            btnEditCell.setOnClickListener(v -> openMainApp());
            inspCard.addView(btnEditCell, ecLp);

            midRow.addView(inspCard);
            box.addView(midRow);

            // Footer buttons: [↗ Править в полном поле] + [▲ Скрыть поле]
            LinearLayout foot = new LinearLayout(this);
            foot.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            fLp.topMargin = dp(5);
            foot.setLayoutParams(fLp);

            Button btnOpenFull = makeSmallBtn("↗ Править в полном поле", 0xFF1D4ED8, 0xFF93C5FD, 9.5f, 5, 3);
            Button btnHideBoard = makeSmallBtn("▲ Скрыть поле", 0xFF171F30, 0xFF94A3B8, 9.5f, 5, 3);

            LinearLayout.LayoutParams ofLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f);
            LinearLayout.LayoutParams hbLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.90f);
            hbLp.leftMargin = dp(4);

            btnOpenFull.setOnClickListener(v -> openMainApp());
            btnHideBoard.setOnClickListener(v -> {
                isBoardDrawerOpen = false;
                refreshOverlayUi();
            });

            foot.addView(btnOpenFull, ofLp);
            foot.addView(btnHideBoard, hbLp);
            box.addView(foot);
        }
        return box;
    }

    private void updateCellInspectorText(AppState st, TextView tv, boolean compact) {
        if (st.cells == null) {
            tv.setText("Поле пусто");
            return;
        }
        int emp = 0, locks = 0;
        for (int i = 1; i <= SolverEngine.MAX_POS_COUNT; i++) {
            SolverEngine.CellState c = st.cells[i];
            if (c == null || c.exist != 1) continue;
            if (c.isEmptyPlaceable()) emp++;
            if (c.isLocked()) locks++;
        }
        int cid = st.inspectedOverlayCellId;
        if (cid < 1 || cid > SolverEngine.MAX_POS_COUNT || st.cells[cid] == null || st.cells[cid].exist != 1) {
            tv.setText("Нажмите на клетку\nПусто: " + emp + " кл.");
            return;
        }
        SolverEngine.CellState cs = st.cells[cid];
        if (compact) {
            tv.setText("#" + cid + ": " + SolverEngine.formatLayersPlain(cs.layers) + " · Пусто:" + emp);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Слои по тапу:\n#").append(cid);
        if (cs.isLocked()) {
            sb.append(" (🔒 ").append(Math.max(cs.lockScore, cs.lockCardScore)).append(")");
        }
        if (!cs.hasBlocks()) {
            sb.append(": пусто\n");
        } else {
            int tot = 0;
            for (SolverEngine.Layer l : cs.layers) tot += l.count;
            sb.append(" (").append(tot).append(" шт.):\n");
            for (int i = cs.layers.size() - 1; i >= 0; i--) {
                SolverEngine.Layer l = cs.layers.get(i);
                String role = (i == cs.layers.size() - 1) ? "• верх " : (i == 0 ? "• низ  " : "• ср.  ");
                sb.append(role).append(SolverEngine.SHORT_NAMES_RU[l.colour]).append("×").append(l.count).append("\n");
            }
        }
        sb.append("Пусто: ").append(emp).append(" кл.");
        if (locks > 0) sb.append(" · Замков: ").append(locks);
        tv.setText(sb.toString());
    }

    private LinearLayout buildDiffDrawerBox(
            final AppState st,
            final SolverEngine.BoardDiffResult pdr,
            final boolean compactSideBySide
    ) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(sdp(6), sdp(5), sdp(6), sdp(6));
        boolean invalidFrame = pdr.invalidFrame;
        boolean cleanMatch = !invalidFrame && pdr.diffs.isEmpty();
        String turnIcon = (pdr.turnIconOnly != null) ? pdr.turnIconOnly.trim() : "";
        boolean hasTurnHint = !turnIcon.isEmpty();
        box.setBackground(roundedBg(
                invalidFrame ? 0xF2450A0A : (cleanMatch ? 0xF2063E2E : 0xF4171210),
                invalidFrame ? 0xFFF87171 : (cleanMatch ? 0xFF10B981 : 0xFFF59E0B),
                1.4f, 10f));

        if (invalidFrame) {
            TextView errMsg = new TextView(this);
            errMsg.setTextColor(0xFFFCA5A5);
            setScaledTextDp(errMsg, compactSideBySide ? 9.2f : 10.0f);
            errMsg.setTypeface(Typeface.DEFAULT_BOLD);
            errMsg.setText((pdr.occlusionGuidanceRu != null && !pdr.occlusionGuidanceRu.isEmpty())
                    ? pdr.occlusionGuidanceRu
                    : "⚠ Экран игры не виден — повторите скан");
            box.addView(errMsg);

            LinearLayout errBtns = new LinearLayout(this);
            errBtns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams ebLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            ebLp.topMargin = sdp(5);
            errBtns.setLayoutParams(ebLp);
            Button btnClose = makeSmallBtn("✕", 0xFF334155, 0xFF94A3B8, 9.4f, 6, 4);
            btnClose.setOnClickListener(v -> {
                st.discardPendingDiffs();
                refreshOverlayUi();
                MainActivity.notifyNativeStateUpdated();
            });
            Button btnRetry = makeSmallBtn("↻ Повторить", 0xFFB91C1C, 0xFFFCA5A5, 9.4f, 6, 4);
            btnRetry.setOnClickListener(v -> triggerBoardDiffScan(false));
            LinearLayout.LayoutParams e1 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            LinearLayout.LayoutParams e2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
            e2.leftMargin = sdp(4);
            errBtns.addView(btnClose, e1);
            errBtns.addView(btnRetry, e2);
            box.addView(errBtns);
            return box;
        }

        // Minimalist top status row: Causal Diagnosis on left + ICON-ONLY turn indicator on right (zero verbose occlusion text!)
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView diagTv = new TextView(this);
        String detBadge = (pdr.detectedTurnBadge != null && !pdr.detectedTurnBadge.isEmpty())
                ? (" · " + pdr.detectedTurnBadge)
                : ((pdr.scannedAngles != null && pdr.scannedAngles.size() > 1)
                        ? (" · ×" + pdr.scannedAngles.size()) : "");
        // аудит: без трафика не заявляем «поле совпадает с игрой» — сверка шла только против экранной доски
        boolean boardFromTraffic = "traffic".equals(lastBoardSource);
        String diagText = (pdr.causalDiagnosisRu != null && !pdr.causalDiagnosisRu.isEmpty())
                ? (cleanMatch && !boardFromTraffic && pdr.causalDiagnosisRu.contains("совпадает")
                        ? "сверка: только экран" : pdr.causalDiagnosisRu)
                : (cleanMatch
                        ? (boardFromTraffic ? "✅ Поле совпадает с игрой" : "сверка: только экран")
                        : ("💡 Изменения: " + pdr.diffs.size() + " кл."));
        diagTv.setText(diagText + detBadge);
        diagTv.setTextColor(cleanMatch ? 0xFF6EE7B7 : 0xFFFDE047);
        setScaledTextDp(diagTv, compactSideBySide ? 9.1f : 9.9f);
        diagTv.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams dtLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        topRow.addView(diagTv, dtLp);

        if (hasTurnHint) {
            Button btnTurnIcon = makeSmallBtn("🔄 " + turnIcon, 0xFF0369A1, 0xFFBAE6FD, 9.3f, 6, 3);
            btnTurnIcon.setOnClickListener(v -> triggerBoardDiffScan(true));
            LinearLayout.LayoutParams tiLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tiLp.leftMargin = sdp(4);
            topRow.addView(btnTurnIcon, tiLp);
        }
        box.addView(topRow);

        if (pdr.occlusionGuidanceRu != null && !pdr.occlusionGuidanceRu.isEmpty()) {
            TextView warnBanner = new TextView(this);
            warnBanner.setText(pdr.occlusionGuidanceRu);
            warnBanner.setTextColor(0xFFFEF08A);
            setScaledTextDp(warnBanner, 8.8f);
            LinearLayout.LayoutParams wbLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wbLp.topMargin = sdp(3);
            warnBanner.setLayoutParams(wbLp);
            box.addView(warnBanner);
        }

        if (cleanMatch) {
            LinearLayout okBtns = new LinearLayout(this);
            okBtns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams obLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            obLp.topMargin = sdp(5);
            okBtns.setLayoutParams(obLp);

            Button btnDone = makeSmallBtn("✓ Ок (Счёт " + (pdr.detectedScore >= 0 ? pdr.detectedScore : st.curScore) + ")",
                    0xFF059669, 0xFF6EE7B7, 9.5f, 6, 4);
            btnDone.setOnClickListener(v -> {
                st.discardPendingDiffs();
                refreshOverlayUi();
                MainActivity.notifyNativeStateUpdated();
            });
            Button btnRescan = makeSmallBtn("↻", 0xFF0F2A44, 0xFF38BDF8, 9.5f, 6, 4);
            btnRescan.setOnClickListener(v -> triggerBoardDiffScan(false));

            LinearLayout.LayoutParams d1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            LinearLayout.LayoutParams d2 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            d2.leftMargin = sdp(4);
            okBtns.addView(btnDone, d1);
            okBtns.addView(btnRescan, d2);
            box.addView(okBtns);
            return box;
        }

        int selCount = 0;
        for (SolverEngine.CellDiff cd : pdr.diffs) if (cd.selected) selCount++;

        final int maxScrollDp = compactSideBySide ? 92 : 108;
        ScrollView diffScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int maxH = sdp(maxScrollDp);
                int hMode = MeasureSpec.getMode(heightMeasureSpec);
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int capped = (hMode == MeasureSpec.UNSPECIFIED)
                        ? MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                        : MeasureSpec.makeMeasureSpec(Math.min(hSize, maxH), hMode);
                super.onMeasure(widthMeasureSpec, capped);
            }
        };
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scLp.topMargin = sdp(4);
        diffScroll.setLayoutParams(scLp);

        LinearLayout listInner = new LinearLayout(this);
        listInner.setOrientation(LinearLayout.VERTICAL);

        for (final SolverEngine.CellDiff d : pdr.diffs) {
            TextView rowTv = new TextView(this);
            rowTv.setTextColor(d.selected ? 0xFFFEF3C7 : 0xFF94A3B8);
            setScaledTextDp(rowTv, compactSideBySide ? 8.9f : 9.5f);
            rowTv.setTypeface(d.selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            rowTv.setPadding(sdp(5), sdp(3), sdp(5), sdp(3));
            rowTv.setBackground(roundedBg(
                    d.selected ? 0xFF451A03 : 0xFF171F30,
                    d.selected ? 0xFFF59E0B : 0xFF475569,
                    1.0f, 5f));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = sdp(3);
            rowTv.setLayoutParams(rlp);

            String chk = d.selected ? "☑ " : "☐ ";
            String line = chk + "#" + d.cellId + ": "
                    + SolverEngine.formatLayersPlain(d.appLayers)
                    + " → " + SolverEngine.formatLayersPlain(d.gameLayers);
            rowTv.setText(line);
            rowTv.setOnClickListener(v -> {
                d.selected = !d.selected;
                st.inspectedOverlayCellId = d.cellId;
                refreshOverlayUi();
            });
            listInner.addView(rowTv);
        }
        diffScroll.addView(listInner);
        box.addView(diffScroll);

        LinearLayout confirmRow = new LinearLayout(this);
        confirmRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        crLp.topMargin = sdp(4);
        confirmRow.setLayoutParams(crLp);

        String applyLbl = compactSideBySide
                ? ("✓ Прим.(" + selCount + ")")
                : ("✓ Привести к игре (" + selCount + ")");
        Button btnApply = makeSmallBtn(applyLbl, 0xFF059669, 0xFF6EE7B7, compactSideBySide ? 8.9f : 9.5f, 6, 4);
        Button btnRescan = makeSmallBtn("↻", 0xFF0F2A44, 0xFF38BDF8, 9.5f, 6, 4);
        Button btnEditInApp = makeSmallBtn("↗", 0xFF1D4ED8, 0xFF93C5FD, 9.5f, 6, 4);
        Button btnCancel = makeSmallBtn("✕", 0xFF7F1D1D, 0xFFFCA5A5, 9.5f, 6, 4);

        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rsLp.leftMargin = sdp(3);
        LinearLayout.LayoutParams edLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        edLp.leftMargin = sdp(3);
        LinearLayout.LayoutParams cnLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cnLp.leftMargin = sdp(3);

        btnApply.setOnClickListener(v -> {
            // Аудит: applySelectedPendingDiffs (состояние + solveBestPlan, UI-вызовов внутри нет) — на worker, не на UI-потоке.
            try {
                worker.execute(() -> {
                    final int n;
                    final boolean rejectSv;
                    final int vfSv;
                    synchronized (st) {
                        boolean hadPending = st.pendingDiffResult != null;
                        int wmSv = replayBaseMoveCount, hSv = replayHandledSeqs.size();
                        // 1.0.87: трафик отстал от реплея (wmSv < moveCounter) — берём свежий скан, без устаревшего трафика
                        boolean trafficStaleSv = wmSv < TrafficState.moveCounter;
                        java.util.Set<Integer> covSv = trafficStaleSv ? new java.util.HashSet<Integer>() : serverCoveredFromTraffic();
                        Map<Integer, List<SolverEngine.Layer>> trSv = trafficStaleSv
                                ? new java.util.HashMap<Integer, List<SolverEngine.Layer>>() : trafficLayersByCell();
                        // 1.0.69 (D69-2б): reject ДО apply — пустой/перекрытый кадр или нет данных
                        SolverEngine.BoardDiffResult pendSv = st.pendingDiffResult;
                        boolean rejSv = pendSv == null || pendSv.invalidFrame || pendSv.hasPopupObstruction || pendSv.diffs == null;
                        // 1.0.83: начало этапа (счёт=0, ходов=0, счёт на экране не выше 0) — поле из шаблона, скан не применяем
                        boolean isLevelStartNoMoves = pendSv != null && st.curScore == 0 && wmSv == 0 && hSv == 0 && pendSv.detectedScore <= 0;
                        boolean skipStartSv = !rejSv && isLevelStartNoMoves;
                        if (rejSv) {
                            st.enqueueLogEvent("save", "СВЕРКА", "SVERKA apply rejected: кадр пустой, перекрыт окном или данные отсутствуют", null, false);
                            n = 0;
                        } else if (skipStartSv) {
                            st.enqueueLogEvent("save", "СВЕРКА", "SVERKA apply skipped: начало этапа (счёт=0, ходов=0) — поле берётся из шаблона, скан не применяется", null, false);
                            n = 0;
                        } else {
                            n = st.applySelectedPendingDiffs(getApplicationContext(), covSv, true, trSv);
                        }
                        rejectSv = rejSv || skipStartSv;
                        vfSv = rejectSv ? 0 : st.lastApplyVerifyFailed; // 1.0.69 (D69-2а)
                        // F2: доска принята со скана — старые ходы трафика не переигрываются поверх неё (1.0.62: baseline-adopt)
                        // 1.0.69 (D69-2а): baseline только при verify без расхождений
                        if (hadPending && !rejectSv && vfSv == 0) baselineAdoptAfterDiff();
                        if (hadPending && !rejectSv && vfSv > 0) {
                            st.enqueueLogEvent("save", "СВЕРКА", "SVERKA verify failed: " + vfSv
                                    + " — replay-база не переключена", null, false);
                        }
                        // 1.0.82: сразу после «Привести к игре» сбрасываем старый снимок меток
                        // и пересчитываем план по обновлённой доске, чтобы метки переставлялись сразу.
                        if (hadPending && !rejectSv) {
                            clearMarkerSnap("sverka");
                            if (solveAllowed(st)) {
                                Map<Integer, SolverEngine.StageCfg> stgsSv = SolverEngine.getStages(getApplicationContext());
                                SolverEngine.StageCfg stgSv = stgsSv.containsKey(st.stageNo) ? stgsSv.get(st.stageNo) : stgsSv.get(1);
                                Map<Integer, List<SolverEngine.Layer>> waitsSv = resolveWaitsFromTrafficOrScreen(st);
                                int emptySv = 0;
                                for (int cidSv = 1; cidSv <= SolverEngine.MAX_POS_COUNT; cidSv++) {
                                    if (st.cells[cidSv] != null && st.cells[cidSv].isEmptyPlaceable()) emptySv++;
                                }
                                String modeSv = st.mode != null ? st.mode : "oracle";
                                if (!"survival".equals(modeSv) && !"oracle".equals(modeSv) && emptySv <= 6) modeSv = "survival"; // 1.0.85: порог 5→6
                                long t0Sv = System.nanoTime();
                                st.lastSolveWaits = waitsSv;
                                // 1.0.83: без руки из трафика план не строим
                                st.lastPlan = (waitsSv == null || waitsSv.isEmpty()) ? null : SolverEngine.solveBestPlan(
                                        st.cells, waitsSv, st.curScore, stgSv != null ? stgSv.targetScore : 0,
                                        modeSv, st.stageNo, false, resolveFutureQueueFromTraffic(st));
                                long msSv = (System.nanoTime() - t0Sv) / 1_000_000L;
                                logPlanLine(st, modeSv, "sverka", st.lastPlan, msSv);
                                if (TrafficState.windowSize() == 3) {
                                    freezeTrioAtSolve(winSigNow(), "sverka");
                                }
                                captureMarkerSnap(st.lastPlan, "sverka", winSigNow());
                            } else {
                                st.lastPlan = null;
                            }
                        }
                        if (hadPending && !rejectSv) {
                            // 1.0.60 F5(а): диагностика — клетка, куда ход положен < 2 с назад, пуста после сверки
                            long nowSv = System.currentTimeMillis();
                            for (TrafficState.PlaceLogEntry pe : TrafficState.snapshotPlaceLog()) {
                                if (pe == null || st.cells == null || pe.cellId < 1 || pe.cellId > SolverEngine.MAX_POS_COUNT) continue;
                                if (nowSv - pe.tsMs >= 2000) continue;
                                SolverEngine.CellState cs = st.cells[pe.cellId];
                                if (cs != null && cs.isEmptyPlaceable()) {
                                    st.enqueueLogEvent("save", "СВЕРКА", "WARN: клетка " + pe.cellId
                                            + " пуста после сверки, ход seq=" + pe.seq + " положен <2с назад", null, false);
                                }
                            }
                            // G5-4: SVERKA — что применено и что защищено (F10 серверные / G3 геометрия)
                            // 1.0.65: adopt-лог (момент, когда скан становится доской) — тег ТРАФИК
                            for (String w : st.lastApplyWarns) st.enqueueLogEvent("save", "ТРАФИК", w, null, false);
                            if (hadPending && (st.lastApplyTraffic > 0 || st.lastApplyApprox > 0)) {
                                st.enqueueLogEvent("save", "ТРАФИК", "ADOPT counts: traffic=" + st.lastApplyTraffic
                                        + " scanOnly=" + st.lastApplyApprox, null, false);
                                if (!st.lastApplyCalib.isEmpty()) {
                                    StringBuilder cb = new StringBuilder("ADOPT calib: ");
                                    for (int ci = 0; ci < st.lastApplyCalib.size(); ci++) {
                                        if (ci > 0) cb.append("; ");
                                        cb.append(st.lastApplyCalib.get(ci));
                                    }
                                    st.enqueueLogEvent("save", "ТРАФИК", cb.toString(), null, false);
                                }
                            }
                            st.enqueueLogEvent("save", "СВЕРКА", "SVERKA apply=" + n
                                    + " traffic=" + st.lastApplyTraffic + " approx=" + st.lastApplyApprox
                                    + " skipServer=" + st.lastApplySkipServer
                                    + " skipGeo=" + st.lastApplySkipGeo
                                    + " selected=" + st.lastApplySelected + " changed=" + st.lastApplyChanged + " forceExact=1"
                                    + " verifyFailed=" + vfSv
                                    + " base=" + wmSv + "->" + replayBaseMoveCount
                                    + " handled=" + hSv + "->" + replayHandledSeqs.size(), null, false);
                        }
                    }
                    mainHandler.post(() -> {
                        if (rejectSv) {
                            Toast.makeText(this, "Сверка не применена: кадр пустой или поле перекрыто — повторите скан", Toast.LENGTH_LONG).show();
                            refreshOverlayUi();
                            return;
                        }
                        Toast.makeText(this, "✓ Поле приведено к игре (" + n + " кл.)", Toast.LENGTH_SHORT).show();
                        if (vfSv > 0) Toast.makeText(this, "Не все клетки совпали с ожидаемым — replay-база не переключена", Toast.LENGTH_LONG).show();
                        refreshOverlayUi();
                        MainActivity.notifyNativeStateUpdated();
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException rej) {
                st.enqueueLogEvent("save", "ТРАФИК", "worker остановлен, apply пропущен", null, false);
            }
        });
        btnRescan.setOnClickListener(v -> triggerBoardDiffScan(false));
        btnEditInApp.setOnClickListener(v -> openMainApp());
        btnCancel.setOnClickListener(v -> {
            st.discardPendingDiffs();
            refreshOverlayUi();
            MainActivity.notifyNativeStateUpdated();
        });

        confirmRow.addView(btnApply, apLp);
        confirmRow.addView(btnRescan, rsLp);
        confirmRow.addView(btnEditInApp, edLp);
        confirmRow.addView(btnCancel, cnLp);
        box.addView(confirmRow);
        return box;
    }

    /**
     * 100% Touch-Through AR Canvas View (FLAG_NOT_TOUCHABLE) drawing:
     * 1) Glowing target circles 1, 2, 3 right inside the real game's target hex cells;
     * 2) Amber hex outlines ! #cid right over differing cells during "? Сверить".
     */
    private final class ArTargetsCanvasView extends View {
        int desiredVisibility = View.VISIBLE;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path hexPath = new Path();
        private final RectF pillRect = new RectF();
        private final int[] winLoc = new int[2];
        ArTargetsCanvasView(Context ctx) {
            super(ctx);
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setStyle(Paint.Style.STROKE);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (isCollapsed) return;
            AppState st = AppState.get();
            if (st.pendingDiffResult != null) return;
            SolverEngine.ScreenBoardGeometry geo = st.screenGeo;
            if (geo == null) return;

            getLocationOnScreen(winLoc);
            float offX = winLoc[0];
            float offY = winLoc[1];

            // 1. Draw AR Target Circles 1-2-3 when AR is active (Combo mode 0 or AR-Only mode 1)
            // 1.0.66 (п.2): маркеры — только по калиброванной с экрана геометрии (default рисует смещённые центры)
            boolean drawSteps = (st.overlayDisplayMode == 0 || st.overlayDisplayMode == 1) && st.sessionActive
                    && geo.calibratedFromScreen && geo.rotationDeg == st.rotationDeg; // 1.0.68 D68-1
            SolverEngine.SolvePlan plan = st.lastPlan;
            Map<Integer, String> cellStepLbl = new LinkedHashMap<>();
            // 1.0.72 (маркеры): снимок (захваченный в solve) рисуется, пока трио не разобрано;
            // без снимка (до solve новой руки) — живой план, но он в снимок не попадает.
            MarkerSnap snap = markerSnap; // 1.0.72: снимок пишется только в solve; onDraw его не снимает и не переснимает
            boolean fromSnap = drawSteps && snap != null;
            List<int[]> srcSteps = new ArrayList<>();
            int mHam = 0, mEmpty = 0;
            boolean mFatal = false, mHamShow = false;
            if (fromSnap) {
                srcSteps.addAll(snap.steps);
                mHam = snap.hammer; mEmpty = snap.finalEmpty;
                mFatal = snap.fatal; mHamShow = snap.hammerShow;
            } else if (drawSteps && plan != null && plan.steps != null) {
                for (SolverEngine.StepMove sm : plan.steps) srcSteps.add(new int[]{sm.targetCellId, sm.stepNum, sm.gainedScore});
                mHam = plan.hammerCellId; mEmpty = plan.finalEmptyCells;
                mFatal = !plan.partialBeforeReroll && plan.recommendReroll && plan.finalEmptyCells == 0;
                mHamShow = mHam > 0 && (plan.deadlockStopAll || plan.finalEmptyCells <= 1 || plan.recommendReroll);
            }
            if (!srcSteps.isEmpty()) {
                boolean fatal = mFatal;
                // Group steps by targetCellId in case two moves land on the same cell
                Map<Integer, Integer> cellFirstStep = new HashMap<>();
                Map<Integer, Integer> cellGain = new HashMap<>();
                // 1.0.64 (п.4): все шаги по клетке — свой круг и своя подпись
                Map<Integer, List<int[]>> cellStepList = new LinkedHashMap<>();
                int ordIdx = 0;
                for (int[] se : srcSteps) {
                    int cid = se[0];
                    ordIdx++;
                    String prev = cellStepLbl.get(cid);
                    cellStepLbl.put(cid, prev == null ? String.valueOf(se[1]) : (prev + "·" + se[1]));
                    // F1: цвет кольца — по порядку в оставшемся списке; подпись — исходный stepNum
                    if (!cellFirstStep.containsKey(cid)) cellFirstStep.put(cid, ordIdx);
                    cellGain.put(cid, (cellGain.containsKey(cid) ? cellGain.get(cid) : 0) + se[2]);
                    cellStepList.computeIfAbsent(cid, k -> new ArrayList<>()).add(new int[]{se[1], ordIdx});
                }

                for (Map.Entry<Integer, String> e : cellStepLbl.entrySet()) {
                    int cid = e.getKey();
                    int totGain = cellGain.get(cid);
                    List<int[]> steps = cellStepList.get(cid);
                    float[] pt = geo.getCellScreenCenter(cid, realScreenW, realScreenH);
                    float cx = pt[0] - offX;
                    float cy = pt[1] - offY;
                    float outerR = Math.max(dp(17), Math.min(dp(26), pt[2] * 0.68f));
                    float innerR = outerR * 0.58f;
                    int nSteps = steps.size();
                    // 1.0.64 (п.4): один шаг — круг ровно в центре клетки; несколько шагов в одну клетку —
                    // отдельный круг на каждый шаг, разнесённые по X, с подписью своего шага
                    float spacing = outerR * 1.25f;
                    for (int k = 0; k < nSteps; k++) {
                        int stepNo = steps.get(k)[0];
                        int ord = steps.get(k)[1];
                        float sx = (nSteps > 1) ? cx + (k - (nSteps - 1) * 0.5f) * spacing : cx;
                        int accent = fatal ? 0xFFF87171
                                : (ord == 1 ? 0xFF34D399 : (ord == 2 ? 0xFF38BDF8 : 0xFFF59E0B));
                        int halo = (accent & 0x00FFFFFF) | 0x38000000;
                        fillPaint.setColor(halo);
                        canvas.drawCircle(sx, cy, outerR, fillPaint);
                        strokePaint.setColor(accent);
                        strokePaint.setStrokeWidth(dp(2.5f));
                        canvas.drawCircle(sx, cy, outerR, strokePaint);
                        fillPaint.setColor(0xE60F172A);
                        canvas.drawCircle(sx, cy, innerR, fillPaint);
                        strokePaint.setColor(0xEEFFFFFF);
                        strokePaint.setStrokeWidth(dp(1.4f));
                        canvas.drawCircle(sx, cy, innerR, strokePaint);
                        String label = String.valueOf(stepNo);
                        textPaint.setColor(Color.WHITE);
                        textPaint.setTextSize(label.length() > 1 ? innerR * 0.92f : innerR * 1.22f);
                        canvas.drawText(label, sx, cy + innerR * 0.40f, textPaint);
                    }

                    // Подпись клетки — одна на клетку, строго под центром (не уезжает на соседнюю стопку)
                    int firstStep = steps.get(0)[1]; // ordIdx — для цвета рамки
                    boolean currentlyOccupiedOrLocked = st.cells != null && cid >= 1 && cid < st.cells.length
                            && st.cells[cid] != null && !st.cells[cid].isEmptyPlaceable();
                    StringBuilder afterStepsSb = new StringBuilder();
                    for (int k = 0; k < nSteps; k++) {
                        int sNum = steps.get(k)[0]; // реальный stepNum, а не ordIdx
                        if (sNum > 1 && (k > 0 || currentlyOccupiedOrLocked)) {
                            if (afterStepsSb.length() > 0) afterStepsSb.append(",");
                            afterStepsSb.append(sNum - 1);
                        }
                    }
                    String afterHint = afterStepsSb.length() > 0 ? ("·после Ш" + afterStepsSb) : "";
                    boolean alsoHammerTarget = (mHam == cid) && (mEmpty <= 2);
                    String tag = "#" + cid + afterHint + (totGain > 0 ? (" +" + totGain) : "") + (alsoHammerTarget ? " 🔨?" : "");
                    textPaint.setTextSize(Math.max(dp(9.2f), outerR * 0.44f));
                    float tw = textPaint.measureText(tag) + dp(9);
                    float th = Math.max(dp(14), outerR * 0.64f);
                    float tagTop = cy + innerR + dp(2);
                    pillRect.set(cx - tw * 0.5f, tagTop, cx + tw * 0.5f, tagTop + th);
                    fillPaint.setColor(0xE60F172A);
                    canvas.drawRoundRect(pillRect, dp(5), dp(5), fillPaint);
                    strokePaint.setColor(firstStep == 1 ? 0xFF34D399 : (firstStep == 2 ? 0xFF38BDF8 : 0xFFF59E0B));
                    strokePaint.setStrokeWidth(dp(1.1f));
                    canvas.drawRoundRect(pillRect, dp(5), dp(5), strokePaint);
                    textPaint.setColor(0xFFFEF9C3);
                    canvas.drawText(tag, cx, pillRect.centerY() + th * 0.28f, textPaint);
                }
            }

            // 1b. Draw Violet-Gold Hammer Target Badge (🔨#cid) when board is critical / deadlocked (even when steps is empty!)
            if (drawSteps && mHam > 0 && mHamShow && !cellStepLbl.containsKey(mHam)) {
                int hCid = mHam;
                float[] pt = geo.getCellScreenCenter(hCid, realScreenW, realScreenH);
                float cx = pt[0] - offX;
                float cy = pt[1] - offY;
                float outerR = Math.max(dp(16), Math.min(dp(24), pt[2] * 0.64f));
                float innerR = outerR * 0.56f;
                int hAccent = 0xFFC084FC;

                fillPaint.setColor(0x40A855F7);
                canvas.drawCircle(cx, cy, outerR, fillPaint);
                strokePaint.setColor(hAccent);
                strokePaint.setStrokeWidth(dp(2.3f));
                canvas.drawCircle(cx, cy, outerR, strokePaint);

                fillPaint.setColor(0xEB2E1065);
                canvas.drawCircle(cx, cy, innerR, fillPaint);
                textPaint.setColor(Color.WHITE);
                textPaint.setTextSize(innerR * 1.05f);
                canvas.drawText("🔨", cx, cy + innerR * 0.36f, textPaint);

                String hTag = "🔨 #" + hCid;
                textPaint.setTextSize(Math.max(dp(9.0f), outerR * 0.44f));
                float tw = textPaint.measureText(hTag) + dp(8);
                float th = Math.max(dp(14), outerR * 0.62f);
                pillRect.set(cx - tw * 0.5f, cy + innerR + dp(2), cx + tw * 0.5f, cy + innerR + dp(2) + th);
                fillPaint.setColor(0xEE2E1065);
                canvas.drawRoundRect(pillRect, dp(5), dp(5), fillPaint);
                strokePaint.setColor(hAccent);
                strokePaint.setStrokeWidth(dp(1.1f));
                canvas.drawRoundRect(pillRect, dp(5), dp(5), strokePaint);
                textPaint.setColor(0xFFF3E8FF);
                canvas.drawText(hTag, cx, pillRect.centerY() + th * 0.28f, textPaint);
            }
        }
    }

    private void releaseCaptureResources() {
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) {}
            imageReader = null;
        }
        if (mediaProjection != null) {
            try { mediaProjection.unregisterCallback(projectionCallback); } catch (Exception ignored) {}
            try { mediaProjection.stop(); } catch (Exception ignored) {}
            mediaProjection = null;
        }
    }

    @Override
    public void onDestroy() {
        stopTrafficCapture();
        // Аудит №6: снять ВСЕ отложенные колбэки (не только analysisPollRunnable),
        // чтобы колбэки не сработали после смерти сервиса.
        analysisHandler.removeCallbacksAndMessages(null);
        if (sActiveService == this) {
            sActiveService = null;
        }
        AnalysisChannel.cancel();
        releaseCaptureResources();
        if (windowManager != null) {
            if (arTargetsView != null) {
                try { windowManager.removeView(arTargetsView); } catch (Exception ignored) {}
                arTargetsView = null;
            }
            if (bottomStripContainer != null) {
                try { windowManager.removeView(bottomStripContainer); } catch (Exception ignored) {}
                bottomStripContainer = null;
            }
            if (rootContainer != null) {
                try { windowManager.removeView(rootContainer); } catch (Exception ignored) {}
                rootContainer = null;
            }
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    private boolean trafficStarted = false;
    private boolean trafficStopLogged = false;
    private boolean levelSessionActive = false;
    private boolean sessionSkipLogged = false;

    /** 1.0.66 (п.1): solve разрешён только в активной сессии; иначе — одна строка на активацию. */
    private boolean solveAllowed(AppState st) {
        if (st.sessionActive) return true;
        if (!sessionSkipLogged) {
            sessionSkipLogged = true;
            st.enqueueLogEvent("save", "ТРАФИК", "solve пропущен: сессия не начата", null, false);
        }
        return false;
    }
    private long lastHandledTrafficSeq = -1L;
    // M1: сигнатура окна последнего решённого плана (solve трафика — только на новую руку)
    private volatile String lastSolvedWindowSig = null;
    // M1.1: сколько записей placeLog уже снято со плана (step-down); сброс там же, где lastSolvedWindowSig
    private int handledPlaceCount = 0;
    // F7(а): seq'ы, уже учтённые в плане (step-down или свежий solve); дубль seq не снимает второй шаг
    private final java.util.Set<Integer> consumedSeqs = new java.util.HashSet<>();
    // 1.0.70 (D70-1): seq-ы замороженного трио (окно на момент его solve); пока не все обработаны — solve запрещён
    // 1.0.72 (маркеры): снимок плана руки. Пишется только при присвоении st.lastPlan в solve; onDraw его не трогает.
    static final class MarkerSnap {
        final String src;
        final String sig;
        final List<int[]> steps; // {cellId, stepNum, gainedScore} в порядке плана
        final int hammer, finalEmpty;
        final boolean fatal, hammerShow;
        MarkerSnap(String src, String sig, List<int[]> steps, int hammer, int finalEmpty,
                   boolean fatal, boolean hammerShow) {
            this.src = src; this.sig = sig; this.steps = steps; this.hammer = hammer;
            this.finalEmpty = finalEmpty; this.fatal = fatal; this.hammerShow = hammerShow;
        }
    }
    private volatile MarkerSnap markerSnap = null;

    private static String winSigNow() {
        synchronized (TrafficState.class) { return TrafficState.windowSignature(); }
    }

    /** 1.0.72: снимок — только из solve; без окна руки (screen-only) снимка нет. */
    private void captureMarkerSnap(SolverEngine.SolvePlan p, String src, String sig) {
        boolean hasWin = sig != null && !sig.endsWith(":");
        if (p == null || p.steps == null || p.steps.isEmpty()) { clearMarkerSnap("no-steps"); return; }
        if (!hasWin) { clearMarkerSnap("no-window"); return; }
        List<int[]> steps = new ArrayList<>();
        for (SolverEngine.StepMove sm : p.steps) steps.add(new int[]{sm.targetCellId, sm.stepNum, sm.gainedScore});
        markerSnap = new MarkerSnap(src, sig, steps, p.hammerCellId, p.finalEmptyCells,
                !p.partialBeforeReroll && p.recommendReroll && p.finalEmptyCells == 0,
                p.hammerCellId > 0 && (p.deadlockStopAll || p.finalEmptyCells <= 1 || p.recommendReroll));
        AppState.get().enqueueLogEvent("save", "МАРКЕРЫ",
                "MARKER SNAP capture src=" + src + " sig=" + sig + " steps=" + steps.size(), null, false);
    }

    private void clearMarkerSnap(String reason) {
        MarkerSnap old = markerSnap;
        if (old == null) return;
        markerSnap = null;
        AppState.get().enqueueLogEvent("save", "МАРКЕРЫ",
                "MARKER SNAP clear reason=" + reason + " (src=" + old.src + ")", null, false);
    }

    /** 1.0.72: трио заморожено и не все seq consumed, окно всё ещё содержит трио. */
    private boolean trioFrozenActive() {
        if (frozenRefreezeOnce) return false; // разрешённый пересчёт после Сверки
        if (frozenTrioSeqs.isEmpty() || replayHandledSeqs.containsAll(frozenTrioSeqs)) return false;
        java.util.Set<Integer> w = parseTrioSeqs(winSigNow());
        return !w.isEmpty() && !java.util.Collections.disjoint(w, frozenTrioSeqs);
    }

    /** 1.0.72: заморозка трио от ПЕРВОГО solve текущего окна (любой источник). */
    private void freezeTrioAtSolve(String sig, String src) {
        if (TrafficState.windowSize() != 3) return;
        java.util.Set<Integer> w = parseTrioSeqs(sig);
        if (w.isEmpty()) return;
        if (!frozenTrioSeqs.isEmpty() && !java.util.Collections.disjoint(w, frozenTrioSeqs)) return;
        frozenTrioSeqs.clear();
        frozenTrioSeqs.addAll(w);
        frozenRefreezeOnce = false;
        consumedSeqs.clear();
        for (Integer fs : frozenTrioSeqs) if (replayHandledSeqs.contains(fs)) consumedSeqs.add(fs);
        AppState.get().enqueueLogEvent("save", "ТРАФИК",
                "ПЛАН frozen trio seqs=" + new java.util.TreeSet<>(frozenTrioSeqs) + " (solve=" + src + ")", null, false);
    }

    private final java.util.Set<Integer> frozenTrioSeqs = new java.util.HashSet<>();
    // 1.0.70 (D70-1 г): после baselineAdopt — один разрешённый пересчёт трио и новая заморозка
    private boolean frozenRefreezeOnce = false;

    /** 1.0.70 (D70-1): seq-ы окна из сигнатуры «passId:seq,seq,…». */
    private static java.util.Set<Integer> parseTrioSeqs(String sig) {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        if (sig == null) return out;
        int colon = sig.indexOf(':');
        if (colon < 0) return out;
        for (String p : sig.substring(colon + 1).split(",")) {
            try { out.add(Integer.parseInt(p.trim())); } catch (NumberFormatException ignored) {}
        }
        return out;
    }
    // G2(а): seq записей placeLog, которые уже обработаны replay (применены или отвергнуты как невалидные)
    private final java.util.Set<Integer> replayHandledSeqs = new java.util.HashSet<>();
    private String lastBoardSource = "screen";
    private int lastFreshResetStageNo = -1;
    // аудит: источник руки для ПЛАН-лога (waits=screen|traffic-window) и баннера неполного экрана
    private String lastWaitsSource = "no-traffic"; // 1.0.85: без ложного «screen» до первого расчёта
    private int lastScreenSeenSlots = 0;
    // M1.1: сколько слотов дало трафиковое окно при последнем resolve (1..3; 0 = screen)
    private int lastTrafficWindowSlots = 0;
    // аудит v2: сколько будущих рук реально взято от сервера (f11) для ПЛАН-лога future=N
    private int lastFutureQueueLen = 0;

    private static long modeBudgetMs(String mode) {
        return SolverEngine.getSearchBudgetMs(mode); // аудит: единый источник бюджетов режимов
    }

    // аудит v2 (server-first): состояние replay'а доски из трафика
    private int serverFirstPassId = 0;
    // 1.0.62 (2/4): модель базы — сколько серверных ходов отражено в st.cells (не номер seq!)
    private int replayBaseMoveCount = 0;
    private int replayBaseScore = 0; // 1.0.72 (B): счёт базы replayBaseMoveCount
    // 1.0.62 (3/4): исход последнего прохода buildBoardFromTraffic: commit | adopt | none
    private volatile String lastReplayOutcome = "none";
    private boolean serverBaseAdopted = false;

    /**
     * Аудит v2.1 (Ф1): ход применяется так, как сказал СЕРВЕР. Порядок игры: сначала карта
     * кладётся на pr.cellId (simulatePlaceCard), ПОСЛЕ этого применяются пары слияния mergeStr
     * "a_b" через SolverEngine.applyMergePairs — поэтому работают все случаи: перелив только
     * что положенной стопки (from==cellId, напр. "10_2"), долив на неё (to==cellId, напр.
     * "32_31") и чистые перестановки стопок доски. ТИХОГО fallback нет: каждая пара слияния
     * либо применена серверным путём, либо получает одну строку лога с причиной (логи
     * дедуплицированы по seq+парe+исходу, т.к. replay пересчитывается на каждом тике трафика).
     */
    private final java.util.Set<String> serverMergeLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // 1.0.61 (3/3): merge-события прохода буферизуются и пишутся/сжигают ключи ТОЛЬКО после коммита прохода
    private static final class PendingMerge {
        final String key;
        final String text;
        PendingMerge(String key, String text) { this.key = key; this.text = text; }
    }
    private final List<PendingMerge> pendingFull = new ArrayList<>();
    private final List<PendingMerge> pendingTail = new ArrayList<>();
    private List<PendingMerge> pendingMerge = pendingFull; // куда пишет logServerMergeOnce текущий проход
    private String lastDiscardSig = "";

    private SolverEngine.SimResult applyServerMergeAndPlace(
            AppState st, SolverEngine.CellState[] board, TrafficState.PlaceLogEntry pr,
            List<SolverEngine.Layer> layers, int simScore, boolean logMerges) {
        boolean hasMerge = pr.mergeStr != null && !pr.mergeStr.trim().isEmpty();
        // G2(б): при mergeStr кладка чистая (без цепочки, съедающей источник слияния)
        SolverEngine.SimResult place = hasMerge
                ? SolverEngine.simulatePlaceCardClean(board, layers, pr.cellId, simScore)
                : SolverEngine.simulatePlaceCard(board, layers, pr.cellId, simScore);
        if (place == null || !place.valid || place.newCells == null) {
            if (logMerges && hasMerge) {
                logServerMergeOnce(st, pr.seq, pr.mergeStr, null, false, "кладка карты на клетку " + pr.cellId + " не удалась");
            }
            return place;
        }
        if (hasMerge) {
            // F4: снимок ПОСЛЕ кладки и ДО пар — чтобы в логе отличить «src опустошён кладкой» от «src пуст при паре»
            SolverEngine.CellState[] afterPlace = logMerges ? SolverEngine.cloneBoard(place.newCells) : null;
            // 1.0.97: волны каскада, разделённые '#' (например 4_11#4_11), должны разрешать
            // сгорания (ELIMINATE_NUM) ПОСЛЕ КАЖДОЙ волны — иначе следующая волна кладёт новый
            // цвет поверх неснятого слоя ×10, и resolveEliminationsOnTouched() его уже не видит
            // (seq55: #11 стал Петля×1→Круг×10→Петля×2 вместо сгорания Круг×10 и Петля×3).
            String[] waves = pr.mergeStr.split("#");
            List<SolverEngine.MergePairResult> mrs = new ArrayList<>();
            int waveScore = simScore;
            int[] comboState = {0, 0};
            boolean firstWave = true;
            for (int wi = 0; wi < waves.length; wi++) {
                String waveStr = waves[wi] != null ? waves[wi].trim() : "";
                if (waveStr.isEmpty()) continue;
                List<SolverEngine.MergePairResult> waveMrs = SolverEngine.applyMergePairs(place.newCells, waveStr);
                mrs.addAll(waveMrs);
                List<Integer> waveTouched = new ArrayList<>();
                for (SolverEngine.MergePairResult mpA : waveMrs) {
                    if (mpA.applied) {
                        place.appliedMergeCells.add(mpA.from);
                        place.appliedMergeCells.add(mpA.to);
                        if (mpA.to >= 1 && mpA.to <= SolverEngine.MAX_POS_COUNT && !waveTouched.contains(mpA.to)) {
                            waveTouched.add(mpA.to);
                        }
                    }
                }
                if (firstWave && pr.cellId >= 1 && pr.cellId <= SolverEngine.MAX_POS_COUNT && !waveTouched.contains(pr.cellId)) {
                    waveTouched.add(pr.cellId);
                }
                firstWave = false;
                SolverEngine.resolveEliminationsOnTouched(place.newCells, waveTouched, waveScore, place, comboState);
                waveScore = place.finalScore;
            }
            if (logMerges) {
                StringBuilder appliedList = new StringBuilder();
                // G5-3: src до кладки (из входной доски), счёт до→после, режим (auto = полная симуляция)
                String diagTail = " score=" + simScore + "->" + place.finalScore + " auto=" + !hasMerge;
                for (SolverEngine.MergePairResult mp : mrs) {
                    String srcPre = (board != null && mp.from >= 1 && mp.from < board.length && board[mp.from] != null)
                            ? SolverEngine.formatLayersPlain(board[mp.from].layers) : "нет клетки";
                    if (mp.applied) {
                        if (appliedList.length() > 0) appliedList.append(", ");
                        appliedList.append(mp.from).append("→").append(mp.to).append(" srcPre=").append(srcPre).append(diagTail);
                    } else {
                        String afterSrc = (afterPlace != null && mp.from >= 1 && mp.from < afterPlace.length && afterPlace[mp.from] != null)
                                ? SolverEngine.formatLayersPlain(afterPlace[mp.from].layers) : "нет клетки";
                        String placedPlain = SolverEngine.formatLayersPlain(layers);
                        String pairKey = mp.from + "_" + mp.to;
                        String pairDetail = "укладка=" + placedPlain + "; src после кладки=" + afterSrc
                                + "; src до пары=" + mp.srcBefore + "; dst до пары=" + mp.dstBefore
                                + "; srcPre=" + srcPre + diagTail;
                        if ("srcEmpty".equals(mp.reason)) {
                            logMergePairSkipOnce(pr.seq, pairKey, mp.reason, pairDetail);
                        } else {
                            logServerMergeOnce(st, pr.seq, null, pairKey, false, mp.reason + "; " + pairDetail);
                        }
                    }
                }
                if (appliedList.length() > 0) {
                    logServerMergeOnce(st, pr.seq, pr.mergeStr, null, true, appliedList.toString());
                }
            }
        }
        return place;
    }

    /**
     * F2: утверждение сверки (applySelectedPendingDiffs) — доска теперь = скан, все ходы трафика,
     * уже записанные в placeLog, считаются учтёнными: watermark replay — max seq снимка,
     * шаги руки — все записи placeLog, дедуп слияний сбрасывается, сигнатура трио — текущая.
     * Вызывается на worker под замком st (как и сам apply).
     */
    /**
     * F10: клетки, известные серверу — клетка кладки и обе стороны слияний из placeLog,
     * плюс клетки рук из placedHands. Для них вижн-срез сливается, а не затирает слои.
     */
    /** 1.0.63: трафиковые слои по клеткам — последняя применённая (replay) запись placeLog на клетку. */
    private Map<Integer, List<SolverEngine.Layer>> trafficLayersByCell() {
        Map<Integer, List<SolverEngine.Layer>> out = new java.util.HashMap<>();
        for (TrafficState.PlaceLogEntry pe : TrafficState.snapshotPlaceLog()) {
            if (pe == null || !replayHandledSeqs.contains(pe.seq)) continue;
            if (pe.cellId < 1 || pe.cellId > SolverEngine.MAX_POS_COUNT) continue;
            if (pe.layers == null || pe.layers.isEmpty()) continue;
            List<SolverEngine.Layer> cp = new ArrayList<>();
            for (SolverEngine.Layer l : pe.layers) if (l != null) cp.add(l.copy());
            out.put(pe.cellId, cp);
        }
        // 1.0.64 (п.3): клетки рук из placedHands — фолбэк, если placeLog по клетке не дал слоёв
        Map<Integer, TrafficState.HandEntry> ph = TrafficState.placedHands;
        if (ph != null) {
            for (TrafficState.HandEntry he : ph.values()) {
                if (he == null || he.cellId < 1 || he.cellId > SolverEngine.MAX_POS_COUNT) continue;
                if (out.containsKey(he.cellId) || he.layers == null || he.layers.isEmpty()) continue;
                List<SolverEngine.Layer> cp = new ArrayList<>();
                for (SolverEngine.Layer l : he.layers) if (l != null) cp.add(l.copy());
                out.put(he.cellId, cp);
            }
        }
        return out;
    }

    private java.util.Set<Integer> serverCoveredFromTraffic() {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        for (TrafficState.PlaceLogEntry pe : TrafficState.snapshotPlaceLog()) {
            // 1.0.62 (4/4): только записи, реально учтённые replay (seq ∈ replayHandledSeqs)
            if (pe == null || !replayHandledSeqs.contains(pe.seq)) continue;
            if (pe.cellId >= 1 && pe.cellId <= SolverEngine.MAX_POS_COUNT) out.add(pe.cellId);
            if (pe.mergeStr == null || pe.mergeStr.trim().isEmpty()) continue;
            for (String part : pe.mergeStr.trim().split("[|#]")) { // 1.0.87: каскадный разделитель #
                String[] ab = part.trim().split("_");
                if (ab.length != 2) continue;
                try {
                    int a = Integer.parseInt(ab[0].trim()), b = Integer.parseInt(ab[1].trim());
                    if (a >= 1 && a <= SolverEngine.MAX_POS_COUNT) out.add(a);
                    if (b >= 1 && b <= SolverEngine.MAX_POS_COUNT) out.add(b);
                } catch (NumberFormatException ignored) { }
            }
        }
        return out;
    }

    /** 1.0.62 (4/4): baseline-adopt после Сверки — база = текущий moveCounter, handled = все hand-ID снимка, без maxSeq; план не трогаем. */
    private void baselineAdoptAfterDiff() {
        AppState st = AppState.get();
        replayProvenance = false; // 1.0.88: сверка — старт не с move=0, используем закладку
        List<TrafficState.PlaceLogEntry> snap = TrafficState.snapshotPlaceLog();
        replayBaseMoveCount = TrafficState.moveCounter;
        replayBaseScore = Math.max(0, TrafficState.score); // 1.0.72 (B)
        handledPlaceCount = snap.size();
        replayHandledSeqs.clear();
        consumedSeqs.clear();
        for (TrafficState.PlaceLogEntry e : snap) {
            if (e != null) { replayHandledSeqs.add(e.seq); consumedSeqs.add(e.seq); }
        }
        replayMoveOrder.clear();
        replayMoveEntries.clear();
        serverMergeLogged.clear();
        // 1.0.105: после Сверки сохраняем текущую доску как закладку — все следующие ходы пишутся в автосейв
        if (st.cells != null && TrafficState.passId > 0) {
            autosaveDonePass = 0;
            replayBaseCells = SolverEngine.cloneBoard(st.cells);
            replayBookmarkMove = replayBaseMoveCount;
            replayBookmarkScore = replayBaseScore;
            lastAutosaveSig = "";
            autosaveWrite(st);
        } else {
            replayBaseCells = null;
            replayBookmarkMove = 0;
            replayBookmarkScore = 0;
            autosaveDiscard(st, "provenance");
        }
        // 1.0.70 (D70-1 г): доска заменена Сверкой — заморозка снимается, один разрешённый пересчёт трио
        frozenTrioSeqs.clear();
        frozenRefreezeOnce = (TrafficState.windowSize() == 3);
        if (TrafficState.windowSize() == 3) {
            lastSolvedWindowSig = TrafficState.windowSignature();
        }
    }

    /** 1.0.62: reject записи replay — всегда, с seq-ID, причиной и счётчиками. */
    private void logReplayReject(AppState st, TrafficState.PlaceLogEntry pr, String reason, int applied, int base, int moveCounter) {
        st.enqueueLogEvent("save", "ТРАФИК", "REPLAY reject seq=" + pr.seq + " reason=" + reason
                + " applied=" + applied + " base=" + base + " moveCounter=" + moveCounter, null, false);
    }

    /** 1.0.65 (п.2): touched минус known; пусто — «нет». */
    private static String suspectList(java.util.Set<Integer> touched, java.util.Set<Integer> known) {
        StringBuilder sb = new StringBuilder();
        for (Integer cid : touched) {
            if (cid == null || cid < 1 || cid > SolverEngine.MAX_POS_COUNT || known.contains(cid)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(cid);
        }
        return sb.length() == 0 ? "нет" : "[" + sb + "]";
    }

    /** 1.0.64 (п.1): reject только при невалидной кладке — причина с занятой клеткой, не «mergeFail». */
    private static String replayRejectReason(TrafficState.PlaceLogEntry pr, SolverEngine.CellState[] board) {
        int cid = pr.cellId;
        if (board != null && cid >= 1 && cid < board.length && board[cid] != null && !board[cid].isEmptyPlaceable()) {
            return "placeInvalid cell=" + cid + " occupied=" + SolverEngine.formatLayersPlain(board[cid].layers);
        }
        return "placeInvalid cell=" + cid;
    }

    private static List<SolverEngine.Layer> resolveReplayLayers(TrafficState.PlaceLogEntry pr,
                                                                Map<Integer, TrafficState.HandEntry> placedHandsSnap) {
        List<SolverEngine.Layer> layers = (pr.layers != null && !pr.layers.isEmpty()) ? pr.layers : null;
        if (layers == null) {
            TrafficState.HandEntry he = placedHandsSnap.get(pr.seq);
            if (he != null && he.layers != null && !he.layers.isEmpty()) layers = he.layers;
        }
        return layers;
    }

    /** 1.0.62: сброс модели базы (новый pass / свежий этап / рестарт). */
    private void resetReplayState() {
        AppState.get().boardImportedFromFile = false; // 1.0.99: рестарт/смена этапа снимает флаг импорта
        replayBaseMoveCount = 0;
        replayBaseScore = 0; // 1.0.72 (B)
        replayHandledSeqs.clear();
        serverBaseAdopted = false;
        serverMergeLogged.clear();
        lastSolvedWindowSig = null;
        frozenTrioSeqs.clear(); // 1.0.70 (D70-1 в)
        clearMarkerSnap("reset");
        frozenRefreezeOnce = false;
        handledPlaceCount = 0;
        consumedSeqs.clear();
        replayProvenance = false; // 1.0.88: новая партия — доказуемость задаётся заново
        replayBaseCells = null; // 1.0.100: сброс закладки доски
        replayBookmarkMove = 0;
        replayBookmarkScore = 0;
        replayMoveOrder.clear();
        replayMoveEntries.clear();
    }

    /** 1.0.62: после успешного commit/adopt план пересчитывается целиком (по st.cells и актуальному окну). */
    private void markBaseChanged(int prevBase, java.util.Set<Integer> prevHandled) {
        lastSolvedWindowSig = null;
    }

    /** G5-2: одна строка на исход replay (mode=full|tail|adopt). */
    private void logReplay(AppState st, String mode, int applied, int moveCounter, int wmBefore, int wmAfter,
                           int calc, boolean commit, List<Integer> order) {
        st.enqueueLogEvent("save", "ТРАФИК", "REPLAY pass=" + TrafficState.passId + " mode=" + mode
                + " applied=" + applied + "/" + moveCounter
                + " wm=" + wmBefore + "->" + wmAfter
                + " calc=" + calc + " traffic=" + TrafficState.score
                + " commit=" + (commit ? "yes" : "no")
                + " order=" + order, null, false);
    }

    /** Аудит v2.1 (Ф1): одна строка лога на пару/ход слияния, без повторов на тиках replay. */
    /** 1.0.64 (п.1): пара пропущена (no-op) — отдельная строка, ключ по seq+паре. */
    private void logMergePairSkipOnce(int seq, String pair, String reason, String detail) {
        String key = seq + ":" + pair + ":skip";
        if (serverMergeLogged.contains(key)) return;
        pendingMerge.add(new PendingMerge(key, "merge pair skipped seq=" + seq + " pair=" + pair + ": " + reason + "; " + detail));
    }

    private void logServerMergeOnce(AppState st, int seq, String mergeStr, String pair,
                                    boolean applied, String detail) {
        // G2(в): ключ без detail — одна пара не логируется ни провалом, ни успехом с разных проходов
        String key = seq + ":" + (pair != null ? pair : String.valueOf(mergeStr));
        if (serverMergeLogged.contains(key)) return; // уже закоммичено прошлым проходом
        String text = applied
                ? "СЛИЯНИЕ seq" + seq + " применено (сервер): " + detail
                : "СЛИЯНИЕ seq" + seq + (pair != null ? " " + pair : " \"" + mergeStr + "\"") + " не применено: " + detail;
        pendingMerge.add(new PendingMerge(key, text));
    }

    /** 1.0.61: коммит прохода — пишем буфер и сжигаем ключи (без повторов уже закоммиченных). */
    private void flushPendingMerges(AppState st, List<PendingMerge> buf) {
        for (PendingMerge pm : buf) {
            if (serverMergeLogged.add(pm.key)) st.enqueueLogEvent("save", "ТРАФИК", pm.text, null, false);
        }
        buf.clear();
    }

    /** 1.0.61: буфер симуляции без коммита — отбрасываем; одна diag-строка, ключи не сжигаются. */
    private void dropPendingMerges(AppState st, List<PendingMerge> buf) {
        if (buf.isEmpty()) return;
        StringBuilder sig = new StringBuilder();
        for (PendingMerge pm : buf) sig.append(pm.key).append(';');
        if (!sig.toString().equals(lastDiscardSig)) {
            lastDiscardSig = sig.toString();
            st.enqueueLogEvent("save", "ТРАФИК", "merge simulation discarded (commit=no): " + buf.size() + " событ.", null, false);
        }
        buf.clear();
    }

    // ===== 1.0.88 AUTOSAVE: тетрадь ходов партии (холодный вход с середины без adopt) =====
    private static final String AUTOSAVE_NAME = "replay_autosave.json";
    private boolean replayProvenance = false; // доска цепочки начата с шаблона при move=0 и adopt не было
    private SolverEngine.CellState[] replayBaseCells = null; // 1.0.100: закладка доски для импорта с середины
    private int replayBookmarkMove = 0;
    private int replayBookmarkScore = 0;
    private final List<Integer> replayMoveOrder = new ArrayList<>(); // порядок применённых ходов (= replayHandledSeqs)
    private final Map<Integer, TrafficState.PlaceLogEntry> replayMoveEntries = new java.util.HashMap<>();
    private String lastAutosaveSig = "";
    private int autosaveDonePass = 0; // после выигрыша тетрадь этой партии не пишем
    private int cachedAutosavePassId = -1;
    private int cachedAutosaveMove = -1;
    private boolean autosaveSkipDiscardOnce = false;
    // 1.0.104: автосейв валиден, но st.stageNo ещё не переключён на этап из passId — ждём следующего тика
    private boolean autosaveWaitStage = false;

    private static final class AutosaveData {
        int passId, stageNo, moveCounter, score, minWinSeq;
        int baseMoveCounter, baseScore;
        boolean provenance;
        SolverEngine.CellState[] baseCells; // 1.0.100: null для обычных сейвов с move=0
        List<TrafficState.PlaceLogEntry> moves = new ArrayList<>();
    }

    private static JSONObject encodeCellsJson(SolverEngine.CellState[] cells) throws Exception {
        JSONObject out = new JSONObject();
        if (cells == null) return out;
        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
            SolverEngine.CellState c = cells[cid];
            if (c == null) continue;
            JSONObject co = new JSONObject();
            co.put("exist", c.exist);
            co.put("lockScore", c.lockScore);
            co.put("lockCardScore", c.lockCardScore);
            JSONArray la = new JSONArray();
            if (c.layers != null) {
                for (SolverEngine.Layer l : c.layers) {
                    if (l == null) continue;
                    JSONObject lo = new JSONObject();
                    lo.put("colour", l.colour);
                    lo.put("count", l.count);
                    la.put(lo);
                }
            }
            co.put("layers", la);
            out.put(String.valueOf(cid), co);
        }
        return out;
    }

    private static SolverEngine.CellState[] decodeCellsJson(JSONObject obj) throws Exception {
        if (obj == null) return null;
        SolverEngine.CellState[] cells = new SolverEngine.CellState[SolverEngine.MAX_POS_COUNT + 1];
        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
            JSONObject co = obj.optJSONObject(String.valueOf(cid));
            if (co == null) continue;
            SolverEngine.CellState c = new SolverEngine.CellState(cid, co.optInt("exist", 0));
            c.lockScore = co.optInt("lockScore", 0);
            c.lockCardScore = co.optInt("lockCardScore", 0);
            JSONArray la = co.optJSONArray("layers");
            if (la != null) {
                for (int i = 0; i < la.length(); i++) {
                    JSONObject lo = la.getJSONObject(i);
                    c.layers.add(new SolverEngine.Layer(lo.getInt("colour"), lo.getInt("count")));
                }
            }
            cells[cid] = c;
        }
        return cells;
    }

    private static int minSeqFromSig(String sig) {
        int min = Integer.MAX_VALUE;
        for (Integer s : parseTrioSeqs(sig)) {
            if (s != null && s < min) min = s;
        }
        return (min == Integer.MAX_VALUE) ? 0 : min;
    }

    private java.io.File autosaveFile() {
        return new java.io.File(getFilesDir(), AUTOSAVE_NAME);
    }

    private void autosaveDiscard(AppState st, String reason) {
        lastAutosaveSig = "";
        cachedAutosavePassId = 0;
        cachedAutosaveMove = -1;
        java.io.File f = autosaveFile();
        if (!f.exists()) return;
        // 1.0.105: вместо безвозвратного удаления переносим в резервную копию .prev
        java.io.File bak = new java.io.File(getFilesDir(), AUTOSAVE_NAME + ".prev");
        try {
            if (bak.exists()) bak.delete();
            if (!f.renameTo(bak)) f.delete();
        } catch (Throwable t) {
            f.delete();
        }
        st.enqueueLogEvent("save", "ТРАФИК", "AUTOSAVE discard reason=" + reason + " (backup=.prev)", null, false);
    }

    private AutosaveData autosaveLoad() {
        java.io.File f = autosaveFile();
        if (!f.exists()) return null;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int got = 0;
            while (got < buf.length) {
                int r = in.read(buf, got, buf.length - got);
                if (r < 0) break;
                got += r;
            }
            JSONObject root = new JSONObject(new String(buf, 0, got, "UTF-8"));
            AutosaveData d = new AutosaveData();
            d.passId = root.getInt("passId");
            d.stageNo = root.getInt("stageNo");
            d.moveCounter = root.getInt("moveCounter");
            d.score = root.optInt("score", 0);
            d.minWinSeq = root.optInt("minWinSeq", 0);
            d.baseMoveCounter = root.optInt("baseMoveCounter", 0);
            d.baseScore = root.optInt("baseScore", 0);
            d.provenance = root.optBoolean("provenanceFromStart", false);
            JSONObject bc = root.optJSONObject("baseCells");
            d.baseCells = (bc != null) ? decodeCellsJson(bc) : null;
            cachedAutosavePassId = d.passId;
            cachedAutosaveMove = d.moveCounter;
            JSONArray mv = root.optJSONArray("moves");
            if (mv != null) {
                for (int i = 0; i < mv.length(); i++) {
                    JSONObject mo = mv.getJSONObject(i);
                    List<SolverEngine.Layer> layers = new ArrayList<>();
                    JSONArray la = mo.optJSONArray("layers");
                    if (la != null) {
                        for (int j = 0; j < la.length(); j++) {
                            JSONObject lo = la.getJSONObject(j);
                            layers.add(new SolverEngine.Layer(lo.getInt("colour"), lo.getInt("count")));
                        }
                    }
                    d.moves.add(new TrafficState.PlaceLogEntry(mo.getInt("seq"), mo.getInt("cellId"),
                            mo.optString("mergeStr", ""), 0L, layers, 0));
                }
            }
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    private void autosaveWrite(AppState st) {
        if (autosaveDonePass != 0 && TrafficState.passId == autosaveDonePass) return;
        boolean hasBookmark = (replayBaseCells != null);
        if (!replayProvenance && !hasBookmark) {
            autosaveDiscard(st, "provenance");
            return;
        }
        try {
            String sig = TrafficState.passId + ":" + replayBaseMoveCount + ":" + (hasBookmark ? "B" + replayBookmarkMove : "F") + ":" + replayMoveOrder;
            if (sig.equals(lastAutosaveSig)) return;
            JSONObject root = new JSONObject();
            root.put("passId", TrafficState.passId);
            root.put("stageNo", st.stageNo);
            root.put("moveCounter", replayBaseMoveCount);
            root.put("score", TrafficState.score);
            root.put("minWinSeq", minSeqFromSig(winSigNow()));
            root.put("provenanceFromStart", replayProvenance);
            if (hasBookmark) {
                root.put("baseMoveCounter", replayBookmarkMove);
                root.put("baseScore", replayBookmarkScore);
                root.put("baseCells", encodeCellsJson(replayBaseCells));
            }
            JSONArray moves = new JSONArray();
            for (Integer seq : replayMoveOrder) {
                TrafficState.PlaceLogEntry pe = replayMoveEntries.get(seq);
                if (pe == null) continue;
                JSONObject mo = new JSONObject();
                mo.put("seq", pe.seq);
                mo.put("cellId", pe.cellId);
                mo.put("mergeStr", pe.mergeStr);
                JSONArray ls = new JSONArray();
                for (SolverEngine.Layer l : pe.layers) {
                    JSONObject lo = new JSONObject();
                    lo.put("colour", l.colour);
                    lo.put("count", l.count);
                    ls.put(lo);
                }
                mo.put("layers", ls);
                moves.put(mo);
            }
            root.put("moves", moves);
            java.io.File f = autosaveFile();
            java.io.File tmp = new java.io.File(f.getParentFile(), AUTOSAVE_NAME + ".tmp");
            try (java.io.FileOutputStream os = new java.io.FileOutputStream(tmp)) {
                os.write(root.toString().getBytes("UTF-8"));
                os.getFD().sync();
            }
            boolean renamed = tmp.renameTo(f);
            if (!renamed) {
                f.delete();
                renamed = tmp.renameTo(f);
            }
            if (!renamed) {
                try { tmp.delete(); } catch (Exception ignored) {}
                st.enqueueLogEvent("save", "ТРАФИК", "AUTOSAVE rename failed pass=" + TrafficState.passId
                        + " move=" + replayBaseMoveCount, null, false);
                return;
            }
            lastAutosaveSig = sig;
            cachedAutosavePassId = TrafficState.passId;
            cachedAutosaveMove = replayBaseMoveCount;
            st.enqueueLogEvent("save", "ТРАФИК", "AUTOSAVE saved pass=" + TrafficState.passId
                    + " move=" + replayBaseMoveCount + " proven=yes", null, false);
        } catch (Throwable t) {
            st.enqueueLogEvent("save", "ТРАФИК", "AUTOSAVE write failed: " + t.getMessage(), null, false);
        }
    }

    private void autosaveAfterCommit(AppState st, SolverEngine.StageCfg scfg) {
        if (scfg != null && scfg.targetScore > 0 && TrafficState.score >= scfg.targetScore) {
            autosaveDonePass = TrafficState.passId;
            autosaveDiscard(st, "win");
            return;
        }
        autosaveWrite(st);
    }

    private void recordMoves(List<TrafficState.PlaceLogEntry> entries, boolean replace) {
        if (replace) {
            replayMoveOrder.clear();
            replayMoveEntries.clear();
        }
        for (TrafficState.PlaceLogEntry e : entries) {
            replayMoveOrder.add(e.seq);
            replayMoveEntries.put(e.seq, e);
        }
    }

    /** 1.0.88: полный replay из файла тетради + placeLog; коммит только при applied==moveCounter и calc==score. */
    private boolean tryRestoreAutosave(AppState st, SolverEngine.StageCfg scfg,
                                       List<TrafficState.PlaceLogEntry> arrival,
                                       Map<Integer, TrafficState.HandEntry> placedHandsSnap,
                                       int prevBase, java.util.Set<Integer> prevHandled) {
        if (!autosaveFile().exists()) return false;
        AutosaveData af = autosaveLoad();
        final int moveCounter = TrafficState.moveCounter;
        if (af == null) { autosaveDiscard(st, "corrupt"); return false; }
        if (af.passId != TrafficState.passId) { autosaveDiscard(st, "pass-mismatch"); return false; }
        int expectedStage = (TrafficState.passId >= 1001 && TrafficState.passId <= 1016)
                ? (TrafficState.passId - 1000) : st.stageNo;
        if (af.stageNo != expectedStage) { autosaveDiscard(st, "stage-mismatch"); return false; }
        // 1.0.104: не удаляем валидный автосейв, если st.stageNo ещё не успел переключиться на этап из passId.
        if (af.stageNo != st.stageNo) { autosaveWaitStage = true; return false; }
        boolean hasBookmark = (af.baseCells != null);
        if (!af.provenance && !hasBookmark) { autosaveDiscard(st, "provenance"); return false; }
        if (af.moveCounter > moveCounter) { autosaveDiscard(st, "restart-move"); return false; }
        if (TrafficState.score >= 0 && af.score > TrafficState.score) {
            autosaveDiscard(st, "restart-score");
            return false;
        }
        int curMinWin = minSeqFromSig(winSigNow());
        if (af.minWinSeq > 0 && curMinWin > 0 && curMinWin < af.minWinSeq) {
            autosaveDiscard(st, "restart-win");
            return false;
        }
        List<TrafficState.PlaceLogEntry> arr2 = new ArrayList<>(af.moves);
        java.util.Set<Integer> fileSeqs = new java.util.HashSet<>();
        for (TrafficState.PlaceLogEntry e : af.moves) fileSeqs.add(e.seq);
        for (TrafficState.PlaceLogEntry pe : arrival) {
            if (pe != null && fileSeqs.add(pe.seq)) arr2.add(pe);
        }
        SolverEngine.CellState[] board = hasBookmark
                ? SolverEngine.cloneBoard(af.baseCells)
                : SolverEngine.createStageBoard(scfg, 0);
        if (board == null) return false;
        int baseMove = hasBookmark ? af.baseMoveCounter : 0;
        int simScore = hasBookmark ? af.baseScore : 0;
        int applied = 0;
        boolean reject = false;
        List<Integer> order = new ArrayList<>();
        List<TrafficState.PlaceLogEntry> entries = new ArrayList<>();
        for (TrafficState.PlaceLogEntry pr : arr2) {
            List<SolverEngine.Layer> layers = resolveReplayLayers(pr, placedHandsSnap);
            if (layers == null) { reject = true; break; }
            SolverEngine.SimResult sr = applyServerMergeAndPlace(st, board, pr, layers, simScore, true);
            if (sr == null || !sr.valid || sr.newCells == null) { reject = true; break; }
            board = sr.newCells;
            simScore = sr.finalScore;
            applied++;
            order.add(pr.seq);
            entries.add(new TrafficState.PlaceLogEntry(pr.seq, pr.cellId, pr.mergeStr, pr.tsMs, layers, pr.slotId));
        }
        if (!reject && (applied > 0 || hasBookmark) && (baseMove + applied == moveCounter) && simScore == TrafficState.score) {
            flushPendingMerges(st, pendingFull);
            st.cells = board;
            st.approxCells.removeAll(trafficKnownCellIds());
            st.curScore = Math.max(0, simScore);
            logReplay(st, hasBookmark ? "bookmark" : "full", applied, moveCounter, prevBase, moveCounter, simScore, true, order);
            replayBaseMoveCount = moveCounter;
            replayBaseScore = simScore;
            replayHandledSeqs.clear();
            replayHandledSeqs.addAll(order);
            recordMoves(entries, true);
            replayProvenance = af.provenance;
            replayBaseCells = hasBookmark ? SolverEngine.cloneBoard(af.baseCells) : null;
            replayBookmarkMove = hasBookmark ? af.baseMoveCounter : 0;
            replayBookmarkScore = hasBookmark ? af.baseScore : 0;
            serverBaseAdopted = true; // 1.0.90: не перечитывать JSON и не переигрывать с нуля каждый тик
            markBaseChanged(prevBase, prevHandled);
            TrafficState.incomplete = false;
            lastReplayOutcome = "commit";
            st.enqueueLogEvent("save", "ТРАФИК", "AUTOSAVE restored pass=" + TrafficState.passId
                    + " applied=" + applied + "/" + moveCounter + " calc=" + simScore
                    + " traffic=" + TrafficState.score, null, false);
            autosaveAfterCommit(st, scfg);
            return true;
        }
        dropPendingMerges(st, pendingFull);
        if (reject && applied < moveCounter && TrafficState.score > simScore) {
            // 1.0.90: возможен временный пропуск слоёв/пакета — оставляем файл до сверки,
            // но для текущего тика уходим в fallback на скан экрана
            autosaveSkipDiscardOnce = true;
            st.enqueueLogEvent("save", "ТРАФИК", "AUTOSAVE skip (fallback to screen) applied=" + applied + "/"
                    + moveCounter + " calc=" + simScore + " traffic=" + TrafficState.score, null, false);
            return false;
        }
        autosaveDiscard(st, "mismatch applied=" + (baseMove + applied) + "/" + moveCounter
                + " calc=" + simScore + " traffic=" + TrafficState.score);
        return false;
    }

    /** 1.0.99: проверка, отличается ли текущая доска от стартового шаблона этапа. */
    private static boolean boardsDifferFromTemplate(SolverEngine.CellState[] cur, SolverEngine.CellState[] tpl) {
        if (cur == null || tpl == null) return false;
        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
            SolverEngine.CellState a = cur[cid];
            SolverEngine.CellState b = tpl[cid];
            if (a == null && b == null) continue;
            if (a == null || b == null) return true;
            if (a.exist != b.exist || a.lockScore != b.lockScore || a.lockCardScore != b.lockCardScore) {
                return true;
            }
            int la = a.layers != null ? a.layers.size() : 0;
            int lb = b.layers != null ? b.layers.size() : 0;
            if (la != lb) return true;
            for (int i = 0; i < la; i++) {
                SolverEngine.Layer x = a.layers.get(i);
                SolverEngine.Layer y = b.layers.get(i);
                if (x == null || y == null || x.colour != y.colour || x.count != y.count) return true;
            }
        }
        return false;
    }

    private boolean buildBoardFromTraffic(AppState st, SolverEngine.StageCfg scfg, boolean isBattle) {
        // Аудит 0.5-2: placeLog читаем только через снимок под замком; placedHands — volatile, читаем один раз в локалку.
        Map<Integer, TrafficState.HandEntry> placedHandsSnap = TrafficState.placedHands;
        List<TrafficState.PlaceLogEntry> placeLogSnap = TrafficState.snapshotPlaceLog();
        if (scfg == null || placedHandsSnap == null) {
            return false;
        }
        // 1.0.88 AUTOSAVE: файл тетради не годится при смене passId или рестарте этапа
        if (TrafficState.passId > 0 && !st.boardImportedFromFile) {
            boolean needCheck = (cachedAutosavePassId < 0)
                    || (cachedAutosavePassId > 0 && cachedAutosavePassId != TrafficState.passId)
                    || (cachedAutosaveMove >= 0 && TrafficState.moveCounter < cachedAutosaveMove);
            if (needCheck && autosaveFile().exists()) {
                AutosaveData af0 = autosaveLoad();
                if (af0 == null) autosaveDiscard(st, "corrupt");
                else if (af0.passId != TrafficState.passId) autosaveDiscard(st, "pass-change");
                else if (TrafficState.moveCounter < af0.moveCounter) autosaveDiscard(st, "restart");
            }
        }
        if (placeLogSnap.isEmpty() && (placedHandsSnap.isEmpty()
                || (TrafficState.moveCounter == 0 && TrafficState.score == 0))) {
            if (TrafficState.moveCounter == 0) {
                // аудит: свежий бой в трафике (placedHands/placeLog пусты, ходов 0) —
                // доска сбрасывается в начальную, чтобы фантомные стопки прошлого боя не приписывались новой доске.
                SolverEngine.CellState[] fresh = SolverEngine.createStageBoard(scfg, 0);
                if (fresh == null) return false;
                // 1.0.99: доска, загруженная из файла сохранения (ИМПОРТ), не затирается шаблоном при move=0.
                // Флаг одноразовый: снимается здесь же (первое срабатывание) и в resetReplayState().
                boolean importedBoard = st.boardImportedFromFile;
                st.boardImportedFromFile = false;
                if (importedBoard && st.cells != null && boardsDifferFromTemplate(st.cells, fresh)) {
                    TrafficState.incomplete = false;
                    serverFirstPassId = TrafficState.passId;
                    resetReplayState();
                    replayProvenance = false;
                    serverBaseAdopted = true;
                    replayBaseMoveCount = TrafficState.moveCounter;
                    replayBaseScore = Math.max(0, TrafficState.score);
                    // 1.0.100: закладка импортированной доски — новые ходы идут поверх неё и переживают перезаход
                    autosaveDonePass = 0; // 1.0.100: после выигрыша на этом passId закладка не должна теряться
                    replayBaseCells = SolverEngine.cloneBoard(st.cells);
                    replayBookmarkMove = TrafficState.moveCounter;
                    replayBookmarkScore = Math.max(0, TrafficState.score);
                    lastAutosaveSig = ""; // 1.0.102: перезаписать закладку даже при том же passId/moveCounter
                    autosaveWrite(st);
                    lastReplayOutcome = "adopt";
                    st.enqueueLogEvent("save", "ТРАФИК",
                            "Загруженная доска сохранена (отличается от шаблона этапа, move=0) — сброс в шаблон пропущен",
                            null, false);
                    return false;
                }
                int occupiedBefore = 0;
                if (st.cells != null) {
                    for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                        if (st.cells[cid] != null && !st.cells[cid].isEmptyPlaceable()) occupiedBefore++;
                    }
                }
                st.cells = fresh;
                st.approxCells.removeAll(trafficKnownCellIds()); // 1.0.68 D68-3: перезапись трафиком
                TrafficState.incomplete = false;
                serverFirstPassId = TrafficState.passId;
                AppState.get().lastPlan = null; // G4(а): новый pass — прежний план невалиден
                clearMarkerSnap("pass");
                resetReplayState();
                replayProvenance = true; // 1.0.88: цепочка начата с шаблона при move=0
                serverBaseAdopted = true; // 1.0.90: свежий старт зафиксирован
                autosaveWrite(st);
                lastReplayOutcome = "commit";
                if (occupiedBefore > 0 || lastFreshResetStageNo != st.stageNo) {
                    lastFreshResetStageNo = st.stageNo;
                    st.enqueueLogEvent("save", "ТРАФИК", "этап начат (ходов 0) — доска сброшена в начальную", null, false);
                }
                return true;
            }
            return false;
        }
        // аудит v2 (server-first): новый passId — состояние replay'а сбрасывается
        if (TrafficState.passId != serverFirstPassId) {
            // 1.0.101: на первом пакете (serverFirstPassId <= 0 -> passId) не затираем
            // флаг импорта, иначе в adopt (ниже) закладка replay_autosave.json не запишется.
            boolean keepImportFlag = st.boardImportedFromFile;
            serverFirstPassId = TrafficState.passId;
            st.lastPlan = null; // G4(а): смена passId на том же этапе — старые кольца не живут
            clearMarkerSnap("pass");
            resetReplayState();
            if (keepImportFlag) st.boardImportedFromFile = true;
            lastReplayOutcome = "none";
        }
        // 1.0.98: рестарт того же этапа без смены passId — сброс состояния replay'а
        if (!st.boardImportedFromFile && (TrafficState.moveCounter < replayBaseMoveCount
                || (TrafficState.score >= 0 && TrafficState.score < replayBaseScore))) {
            int oldBaseMove = replayBaseMoveCount;
            int oldBaseScore = replayBaseScore;
            st.lastPlan = null;
            clearMarkerSnap("restart");
            resetReplayState();
            lastReplayOutcome = "none";
            autosaveDiscard(st, "restart");
            st.enqueueLogEvent("save", "ТРАФИК",
                    "REPLAY автосброс (рестарт этапа pass=" + TrafficState.passId
                            + "): move=" + TrafficState.moveCounter + "<" + oldBaseMove
                            + " или score=" + TrafficState.score + "<" + oldBaseScore,
                    null, false);
        }
        dropPendingMerges(st, pendingFull);
        dropPendingMerges(st, pendingTail);
        pendingMerge = pendingFull;

        // 1.0.62: seq — ID стопки в окне руки, НЕ номер хода. Порядок = порядок прибытия в placeLog;
        // дедуп по ID с сохранением первого появления; числовых сортировок и watermark'ов нет.
        List<TrafficState.PlaceLogEntry> arrival = new ArrayList<>();
        java.util.Set<Integer> seenIds = new java.util.HashSet<>();
        for (TrafficState.PlaceLogEntry pe : placeLogSnap) {
            if (pe != null && seenIds.add(pe.seq)) arrival.add(pe);
        }
        final int moveCounter = TrafficState.moveCounter;
        final int prevBase = replayBaseMoveCount;
        final java.util.Set<Integer> prevHandled = new java.util.HashSet<>(replayHandledSeqs);

        // ПОЛНЫЙ replay с нуля: пропускаем, если база уже заякорена (adopt/SVERKA),
        // иначе на каждом тике спамит старый REPLAY reject (например seq=34 в отчёте 180041).
        if (!serverBaseAdopted) {
            SolverEngine.CellState[] board = SolverEngine.createStageBoard(scfg, 0);
            if (board == null) return false;
            int simScore = 0;
            int applied = 0;
            boolean fullReject = false;
            List<Integer> appliedOrder = new ArrayList<>(); // REPLAY order = фактический порядок применения
            List<TrafficState.PlaceLogEntry> appliedEntries = new ArrayList<>(); // 1.0.88: тетрадь ходов
            boolean fullLogMerges = arrival.size() == moveCounter;
            for (TrafficState.PlaceLogEntry pr : arrival) {
                List<SolverEngine.Layer> layers = resolveReplayLayers(pr, placedHandsSnap);
                if (layers == null) {
                    logReplayReject(st, pr, "noLayers", applied, prevBase, moveCounter);
                    fullReject = true;
                    break;
                }
                SolverEngine.SimResult sr = applyServerMergeAndPlace(st, board, pr, layers, simScore, fullLogMerges);
                if (sr == null || !sr.valid || sr.newCells == null) {
                    logReplayReject(st, pr, replayRejectReason(pr, board), applied, prevBase, moveCounter);
                    fullReject = true;
                    break;
                }
                board = sr.newCells;
                simScore = sr.finalScore;
                applied++;
                appliedOrder.add(pr.seq);
                appliedEntries.add(new TrafficState.PlaceLogEntry(pr.seq, pr.cellId, pr.mergeStr, pr.tsMs, layers, pr.slotId));
            }
            boolean scoreGate = (TrafficState.score < 0 || simScore == TrafficState.score);
            // 1.0.89: move=0 с пустым журналом — шаблон этапа уже на доске, коммитим его (AUTOSAVE на старте)
            if (!fullReject && applied == moveCounter && scoreGate && (applied > 0 || moveCounter == 0)) {
                flushPendingMerges(st, pendingFull); // merge-события полного прохода — только после коммита
                st.cells = board;
                st.approxCells.removeAll(trafficKnownCellIds()); // 1.0.68 D68-3: перезапись трафиком
                st.curScore = Math.max(0, simScore); // G2(г): счёт — из принятого replay
                logReplay(st, "full", applied, moveCounter, prevBase, moveCounter, simScore, true, appliedOrder);
                replayBaseMoveCount = moveCounter;
                replayBaseScore = simScore; // 1.0.72 (B)
                replayHandledSeqs.clear();
                replayHandledSeqs.addAll(appliedOrder);
                recordMoves(appliedEntries, true); // 1.0.88
                replayProvenance = true;
                serverBaseAdopted = true; // 1.0.90: переход в tail-режим после полного replay
                markBaseChanged(prevBase, prevHandled);
                TrafficState.incomplete = false;
                lastReplayOutcome = "commit";
                autosaveAfterCommit(st, scfg); // 1.0.88
                return true;
            }
            dropPendingMerges(st, pendingFull); // полный проход не закоммичен

            // 1.0.88 AUTOSAVE: холодный вход — восстановление тетради ходов перед adopt
            // 1.0.102: если пользователь только что импортировал доску из файла (st.boardImportedFromFile),
            // не перезаписываем её старым replay_autosave.json — идём сразу в adopt и обновляем закладку.
            autosaveSkipDiscardOnce = false;
            autosaveWaitStage = false;
            if (!st.boardImportedFromFile
                    && tryRestoreAutosave(st, scfg, arrival, placedHandsSnap, prevBase, prevHandled)) {
                return true;
            }
            if (autosaveWaitStage) {
                // 1.0.104: ранний выход до adopt — автосейв не удаляем, serverBaseAdopted не ставим
                autosaveWaitStage = false;
                return false;
            }

            // СЕРЕДИНА ЭТАПА: полный replay с нуля неприменим — экранная доска принимается базой ОДИН раз
            serverBaseAdopted = true;
            replayProvenance = false; // 1.0.88: adopt — тетрадь этой партии не доказуема
            // 1.0.100: импорт на середине партии — создаём закладку доски и не удаляем автосейв
            boolean importedMidAdopt = st.boardImportedFromFile && st.cells != null;
            if (importedMidAdopt) {
                st.boardImportedFromFile = false;
                autosaveDonePass = 0;
                replayBaseCells = SolverEngine.cloneBoard(st.cells);
                replayBookmarkMove = moveCounter;
                replayBookmarkScore = Math.max(0, TrafficState.score);
                lastAutosaveSig = ""; // 1.0.102: перезаписать закладку даже при том же passId/moveCounter
                autosaveSkipDiscardOnce = true;
            }
            if (!autosaveSkipDiscardOnce) {
                autosaveDiscard(st, "provenance");
            }
            autosaveSkipDiscardOnce = false;
            replayBaseMoveCount = moveCounter;
            replayBaseScore = Math.max(0, TrafficState.score); // 1.0.72 (B)
            replayHandledSeqs.clear();
            for (TrafficState.PlaceLogEntry pe : arrival) replayHandledSeqs.add(pe.seq);
            markBaseChanged(prevBase, prevHandled);
            logReplay(st, "adopt", applied, moveCounter, prevBase, moveCounter, simScore, false, appliedOrder);
            TrafficState.incomplete = false;
            if (importedMidAdopt) autosaveWrite(st); // 1.0.100: закладка импорта записывается после обновления базы
            lastReplayOutcome = "adopt";
            st.enqueueLogEvent("save", "ТРАФИК", "adopt: доска принята с экрана (база=" + moveCounter
                    + ", replay с нуля applied=" + applied + "/" + moveCounter + ", calc=" + simScore
                    + " vs traffic=" + TrafficState.score + ") — далее ходы только от сервера", null, false);
            return false;
        }

        // ХВОСТ: кандидаты = записи снимка минус уже учтённые ID, в порядке прибытия; первый reject = стоп
        SolverEngine.CellState[] tail = st.cells != null ? SolverEngine.cloneBoard(st.cells) : null;
        if (tail == null) return false;
        pendingMerge = pendingTail;
        int tailScore = replayBaseScore; // 1.0.72 (B): база хвоста — счёт базы replay, не экрана
        final int tailBase = replayBaseScore; // 1.0.64 (п.2): база счёта для разбивки рассинхрона
        int tailElimSum = 0, tailComboSum = 0; // elim = waveBase (без комбо), combo = комбо-бонус
        int candidates = 0;
        for (TrafficState.PlaceLogEntry pe : arrival) if (!replayHandledSeqs.contains(pe.seq)) candidates++;
        List<Integer> tailOrder = new ArrayList<>();
        List<TrafficState.PlaceLogEntry> tailEntries = new ArrayList<>(); // 1.0.88
        boolean tailReject = false;
        // 1.0.65 (п.2): клетки, известные трафику (placement с слоями из трафика + placedHands) — для suspectScanOnly
        java.util.Set<Integer> tailKnown = new java.util.HashSet<>();
        for (TrafficState.PlaceLogEntry pe : arrival) {
            if (pe != null && pe.cellId >= 1 && resolveReplayLayers(pe, placedHandsSnap) != null) tailKnown.add(pe.cellId);
        }
        for (TrafficState.HandEntry he : placedHandsSnap.values()) {
            if (he != null && he.cellId >= 1 && he.layers != null && !he.layers.isEmpty()) tailKnown.add(he.cellId);
        }
        // 1.0.68 (D68-3): approx-клетки (adopt со скана) — не «известные трафику» на старте хвоста → попадают в suspect
        tailKnown.removeAll(st.approxCells);
        // клетки, которых касались применённые хвостовые записи (кладка + стороны пар)
        java.util.TreeSet<Integer> tailTouched = new java.util.TreeSet<>();
        for (TrafficState.PlaceLogEntry pr : arrival) {
            if (replayHandledSeqs.contains(pr.seq)) continue;
            List<SolverEngine.Layer> layers = resolveReplayLayers(pr, placedHandsSnap);
            if (layers == null) {
                logReplayReject(st, pr, "noLayers", tailOrder.size(), replayBaseMoveCount, moveCounter);
                tailReject = true;
                break;
            }
            SolverEngine.SimResult sr = applyServerMergeAndPlace(st, tail, pr, layers, tailScore, true);
            if (sr == null || !sr.valid || sr.newCells == null) {
                logReplayReject(st, pr, replayRejectReason(pr, tail), tailOrder.size(), replayBaseMoveCount, moveCounter);
                tailReject = true;
                break;
            }
            tail = sr.newCells;
            tailScore = sr.finalScore;
            tailElimSum += sr.gainedScore - sr.comboBonusScore;
            tailComboSum += sr.comboBonusScore;
            tailOrder.add(pr.seq);
            tailEntries.add(new TrafficState.PlaceLogEntry(pr.seq, pr.cellId, pr.mergeStr, pr.tsMs, layers, pr.slotId));
            if (pr.cellId >= 1) tailTouched.add(pr.cellId);
            tailTouched.addAll(sr.appliedMergeCells); // 1.0.66 (п.5): только реально применённые пары
        }
        int tailApplied = tailOrder.size();
        boolean tailScoreOk = (TrafficState.score < 0 || tailScore == TrafficState.score);
        if (!tailReject && tailApplied > 0 && replayBaseMoveCount + tailApplied == moveCounter && tailScoreOk) {
            flushPendingMerges(st, pendingTail); // merge-события хвоста — только после коммита
            st.cells = tail;
            st.approxCells.removeAll(trafficKnownCellIds()); // 1.0.68 D68-3: перезапись трафиком
            st.curScore = Math.max(0, tailScore);
            logReplay(st, "tail", tailApplied, moveCounter, prevBase, moveCounter, tailScore, true, tailOrder);
            replayBaseMoveCount = moveCounter;
            replayBaseScore = tailScore; // 1.0.72 (B)
            replayHandledSeqs.addAll(tailOrder);
            recordMoves(tailEntries, false); // 1.0.88
            markBaseChanged(prevBase, prevHandled);
            TrafficState.incomplete = false;
            lastReplayOutcome = "commit";
            autosaveAfterCommit(st, scfg); // 1.0.88
            return true;
        }
        // 1.0.96: дублирующийся/пустой battle-пакет (0 новых ходов, wm и счёт совпадают) —
        // доска по-прежнему закоммичена от трафика, не сбрасываем lastReplayOutcome в "none".
        boolean idleDuplicateOk = !tailReject
                && tailApplied == 0
                && replayBaseMoveCount == moveCounter
                && tailScoreOk
                && "commit".equals(lastReplayOutcome);
        if (!idleDuplicateOk) {
            lastReplayOutcome = "none";
        }
        if (replayBaseMoveCount + candidates < moveCounter) {
            // coverage deficit: снимок не покрывает ходы сервера — база с экрана переякоривается (без skip по seq)
            st.enqueueLogEvent("save", "ТРАФИК", "coverage deficit: base=" + replayBaseMoveCount
                    + " candidates=" + candidates + " moveCounter=" + moveCounter, null, false);
            replayBaseMoveCount = moveCounter;
            replayBaseScore = Math.max(0, TrafficState.score); // 1.0.72 (B)
            replayHandledSeqs.clear();
            for (TrafficState.PlaceLogEntry pe : arrival) replayHandledSeqs.add(pe.seq);
            markBaseChanged(prevBase, prevHandled);
            replayProvenance = false; // 1.0.88: adopt — тетрадь не доказуема
            autosaveDiscard(st, "provenance");
            dropPendingMerges(st, pendingTail);
            TrafficState.incomplete = false;
            lastReplayOutcome = "adopt";
            st.enqueueLogEvent("save", "ТРАФИК", "adopt-refresh: база с экрана переякорена (база=" + moveCounter + ")", null, false);
            return false;
        }
        logReplay(st, "tail", tailApplied, moveCounter, prevBase, prevBase, tailScore, false, tailOrder);
        if (tailApplied > 0 && !tailReject && !tailScoreOk) {
            // рассинхрон: последнюю валидную серверную доску не трогаем
            TrafficState.incomplete = true;
            // 1.0.64 (п.2): разбивка — база + слияния (0 по конструкции) + исключения + комбо = calc
            st.enqueueLogEvent("save", "ТРАФИК", "рассинхрон: score calc=" + tailScore + " vs traffic=" + TrafficState.score
                    + " | base=" + tailBase + " mergeScore=0 elimScore=" + tailElimSum + " combo=" + tailComboSum
                    + " seqs=" + tailOrder + " suspectScanOnly=" + suspectList(tailTouched, tailKnown), null, false);
        }
        return false;
    }

    /**
     * 1.0.71 (D71-2): кросс-чек верхов стопок руки скана с трафиковым окном руки.
     * Несовпадение верхнего цвета в слоте, который есть в обоих источниках → WARN «traffic hands mismatch».
     * Без трафикового окна проверки нет (ничего не пишем).
     */
    private void checkHandsVsTraffic(AppState st, Map<Integer, List<SolverEngine.Layer>> screenHands) {
        if (screenHands == null) return;
        Map<Integer, List<SolverEngine.Layer>> tw = TrafficState.snapshotWindowWaits();
        if (tw == null || tw.isEmpty() || st == null) return;
        StringBuilder bad = new StringBuilder();
        for (int i = 1; i <= 3; i++) {
            List<SolverEngine.Layer> t = tw.get(i);
            List<SolverEngine.Layer> sc = screenHands.get(i);
            if (t == null || t.isEmpty() || sc == null || sc.isEmpty()) continue;
            int tTop = t.get(t.size() - 1).colour;
            int sTop = sc.get(sc.size() - 1).colour;
            if (tTop != sTop) {
                if (bad.length() > 0) bad.append("; ");
                bad.append("слот ").append(i).append(": экран ").append(sTop).append(" ↔ трафик ").append(tTop);
            }
        }
        if (bad.length() > 0) {
            st.enqueueLogEvent("save", "РУКА", "WARN traffic hands mismatch: " + bad, null, false);
        }
    }

    private Map<Integer, List<SolverEngine.Layer>> resolveWaitsFromTrafficOrScreen(AppState st) {
        // M1.1: окно руки ЛЮБОГО размера (1..3 непустых стопок) — трафиковый источник.
        // Окно сжимается внутри руки ([7,8,9] -> [7,9] -> [9]): ждём столько слотов, сколько
        // реально осталось, вместо протухших экранных трёх. Экранный fallback — только при
        // пустом окне (нет руки в трафике).
        // 1.0.86: passId и снимок окна читаем атомарно под монитором TrafficState
        Map<Integer, List<SolverEngine.Layer>> tw;
        synchronized (TrafficState.class) {
            boolean passMatchesStage = (TrafficState.passId <= 0) || (TrafficState.passId == st.stageNo + 1000);
            tw = passMatchesStage
                    ? TrafficState.snapshotWindowWaits()
                    : java.util.Collections.emptyMap();
        }
        if (!tw.isEmpty()) {
            int seen = 0;
            for (int i = 1; i <= 3; i++) {
                List<SolverEngine.Layer> sl = st.waits.get(i);
                if (sl != null && !sl.isEmpty()) seen++;
            }
            lastWaitsSource = "traffic-window";
            lastScreenSeenSlots = seen;
            lastTrafficWindowSlots = tw.size();
            return tw;
        }
        // 1.0.83: экранный fallback руки убран — пустое окно трафика = руки нет
        lastWaitsSource = "no-traffic";
        lastScreenSeenSlots = 0;
        lastTrafficWindowSlots = 0;
        return java.util.Collections.emptyMap();
    }

    /**
     * Очередь реальных будущих рук из трафика (f11 futureGroups) для предиктора.
     * Каждая группа futureGroups — одна будущая рука (3 стопки слоёв).
     * Возвращает null, если захват остановлен, passId не соответствует текущему этапу
     * (passId != stageNo + 1000), или трафик не дал будущих рук (предиктор — табличный).
     */
    private List<List<SolverEngine.Layer>>[] resolveFutureQueueFromTraffic(AppState st) {
        lastFutureQueueLen = 0;
        if (!isRunning()) return null;
        if (st == null) return null;
        // Аудит 0.5-3: passId и futureGroups читаем одним снимком под synchronized(TrafficState.class) —
        // между раздельными чтениями мог прилететь updateBattle следующего боя.
        final int pidSnap;
        final List<List<TrafficState.HandEntry>> groupsSnap;
        synchronized (TrafficState.class) {
            pidSnap = TrafficState.passId;
            groupsSnap = TrafficState.futureGroups == null ? null : new ArrayList<>(TrafficState.futureGroups);
        }
        if (pidSnap != st.stageNo + 1000) return null;
        if (groupsSnap == null || groupsSnap.isEmpty()) return null;
        List<List<List<SolverEngine.Layer>>> hands = new ArrayList<>();
        for (List<TrafficState.HandEntry> grp : groupsSnap) {
            if (grp == null || grp.size() != 3) continue;
            List<List<SolverEngine.Layer>> hand = new ArrayList<>(3);
            boolean ok = true;
            for (TrafficState.HandEntry hi : grp) {
                if (hi == null || hi.layers == null || hi.layers.isEmpty()) { ok = false; break; }
                hand.add(new ArrayList<>(hi.layers));
            }
            if (ok) hands.add(hand);
        }
        if (hands.isEmpty()) return null;
        @SuppressWarnings("unchecked")
        List<List<SolverEngine.Layer>>[] queue = hands.toArray(new List[0]);
        lastFutureQueueLen = queue.length;
        return queue;
    }

    /** 1.0.66 (п.4): waits по слотам 1..3 одной строкой, «-» — пустой слот. */
    private static String formatWaitsSlots(Map<Integer, List<SolverEngine.Layer>> w) {
        StringBuilder sb = new StringBuilder("[");
        for (int sid = 1; sid <= 3; sid++) {
            if (sid > 1) sb.append(",");
            List<SolverEngine.Layer> l = (w != null) ? w.get(sid) : null;
            sb.append(sid).append(":").append((l == null || l.isEmpty()) ? "-" : SolverEngine.formatLayersPlain(l));
        }
        return sb.append("]").toString();
    }

    private String formatBoardCompact(AppState st) {
        if (st == null || st.cells == null) return "";
        StringBuilder sb = new StringBuilder(192);
        sb.append("Эт.").append(st.stageNo).append(" счёт=").append(st.curScore).append(" [");
        boolean first = true;
        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
            SolverEngine.CellState c = st.cells[cid];
            if (c == null || c.exist != 1) continue;
            boolean hasLock = (c.lockScore > st.curScore || c.lockCardScore > st.curScore);
            boolean hasLay = (c.layers != null && !c.layers.isEmpty());
            if (!hasLock && !hasLay) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append(cid).append(':');
            if (c.lockScore > st.curScore) sb.append("LS").append(c.lockScore).append(':');
            if (c.lockCardScore > st.curScore) sb.append("LC").append(c.lockCardScore).append(':');
            if (hasLay) {
                for (int i = 0; i < c.layers.size(); i++) {
                    if (i > 0) sb.append('.');
                    SolverEngine.Layer l = c.layers.get(i);
                    sb.append(l.colour).append('_').append(l.count);
                }
            } else {
                sb.append('-');
            }
        }
        return sb.append(']').toString();
    }

    private void logPlanLine(AppState st, String mode, String src, SolverEngine.SolvePlan p, long elapsedMs) {
        StringBuilder steps = new StringBuilder();
        if (p != null && p.steps != null && !p.steps.isEmpty()) {
            for (int i = 0; i < p.steps.size(); i++) {
                if (i > 0) steps.append(",");
                SolverEngine.StepMove s = p.steps.get(i);
                steps.append("s").append(s.slotId).append("->").append(s.targetCellId);
            }
        } else {
            steps.append("нет");
        }
        int fs = (p != null) ? p.finalScore : st.curScore;
        int fe = (p != null) ? p.finalEmptyCells : -1;
        long budgetMs = modeBudgetMs(mode);
        String tail = (elapsedMs >= budgetMs)
                ? (elapsedMs + " мс, упёрся в лимит")
                : ("Рассчитал: " + elapsedMs + " мс");
        String line = "Эт." + st.stageNo + " счёт=" + st.curScore + " режим=" + mode
                + " источник=" + src + " waits=" + lastWaitsSource + " waitsSlots=" + formatWaitsSlots(st.lastSolveWaits)
                + " future=" + lastFutureQueueLen + " шаги: " + steps
                + " итог=" + fs + " пусто=" + fe
                + " " + tail;
        String boardSnap = formatBoardCompact(st);
        if (boardSnap != null && !boardSnap.isEmpty()) {
            st.enqueueLogEvent("save", "ДОСКА", boardSnap, null, false);
        }
        st.enqueueLogEvent("save", "ПЛАН", line, null, false);
    }

    private void syncFromTrafficState(boolean isBattle) {
        // аудит: passId/score/moveCounter/updateSeq одним снимком под замком TrafficState.class
        final int passIdSnap, scoreSnap, moveCounterSnap;
        final long updateSeqSnap;
        final String windowSigSnap; // M1
        final int windowSizeSnap;   // M1.1
        synchronized (TrafficState.class) {
            passIdSnap = TrafficState.passId;
            scoreSnap = TrafficState.score;
            moveCounterSnap = TrafficState.moveCounter;
            updateSeqSnap = TrafficState.updateSeq;
            windowSigSnap = TrafficState.windowSignature();
            windowSizeSnap = TrafficState.windowSize();
        }
        if (passIdSnap < 1001 || passIdSnap > 1016) return;
        int targetStage = passIdSnap - 1000;
        AppState st = AppState.get();
        boolean changed = false;
        if (targetStage != st.stageNo && !st.boardImportedFromFile) {
            synchronized (st) {
                try { st.changeStage(this, targetStage); } catch (Throwable t) { st.stageNo = targetStage; }
                st.curScore = Math.max(0, scoreSnap);
                st.lastPlan = null;
                clearMarkerSnap("stage");
                lastSolvedWindowSig = null; // M1: смена этапа — прежняя рука невалидна
                frozenTrioSeqs.clear(); // 1.0.70 (D70-1 в)
                frozenRefreezeOnce = false;
                handledPlaceCount = 0;
                consumedSeqs.clear();
                changed = true;
                st.enqueueLogEvent("save", "ТРАФИК", "этап из трафика: Эт." + targetStage + " (score=" + st.curScore + ")", null, false);
                if (moveCounterSnap > 0) {
                    TrafficState.incomplete = true;
                    st.enqueueLogEvent("save", "ТРАФИК", "доска неполная, привязка по экрану ещё не сделана", null, false);
                }
            }
        } else if (scoreSnap >= 0 && scoreSnap != st.curScore) {
            synchronized (st) {
                st.curScore = scoreSnap;
                changed = true;
            }
        }
        long seq = updateSeqSnap;
        if (seq != lastHandledTrafficSeq && st.cells != null) {
            lastHandledTrafficSeq = seq;
            changed = true;
            // Аудит 0.5-1: solve трафикового пути — на worker (как экранный скан и режим-совет), не на главном/analysis-потоке.
            // Аудит №6: при остановленном/переполненном worker — одна строка в лог и без падения потока.
            try {
                worker.execute(() -> {
                    synchronized (st) {
                        try {
                            Map<Integer, SolverEngine.StageCfg> sMap = SolverEngine.getStages(this);
                            SolverEngine.StageCfg scfg = sMap != null ? sMap.get(st.stageNo) : null;
                            boolean builtFromTraffic = buildBoardFromTraffic(st, scfg, isBattle);
                            lastBoardSource = builtFromTraffic ? "traffic" : "screen";
                            Map<Integer, List<SolverEngine.Layer>> waits = resolveWaitsFromTrafficOrScreen(st);
                            // M1.1: solve — только на НОВОЕ ТРИО (окно 3 стопки и сигнатура новая).
                            // Сжатие окна внутри руки ([7,8,9] -> [7,9] -> [9], size 1..2) — НЕ solve:
                            // по st.lastPlan снимается сделанный шаг (step-down), метки 3->2->1,
                            // refresh проходит без ПЛАН-лога. F1-replay доски выше — как раньше,
                            // на каждый тик updateSeq.
                            String sigSeqs = (windowSigSnap != null && windowSigSnap.indexOf(':') >= 0)
                                    ? windowSigSnap.substring(windowSigSnap.indexOf(':') + 1) : "";
                            boolean windowEmpty = sigSeqs.isEmpty();
                            boolean trioNew = (windowSizeSnap == 3 && !windowEmpty
                                    && !windowSigSnap.equals(lastSolvedWindowSig));
                            // 1.0.62 (3/4): после успешного COMMIT или ADOPT — план пересчитывается целиком по st.cells и окну;
                            // STEPDOWN в этом тике не выполняется (доска уже включает ходы replay).
                            String replayOutcome = lastReplayOutcome;
                            boolean replanAfterReplay = !windowEmpty && ("commit".equals(replayOutcome) || "adopt".equals(replayOutcome));
                            List<TrafficState.PlaceLogEntry> placeSnap = TrafficState.snapshotPlaceLog();
                            if (windowEmpty) {
                                handledPlaceCount = placeSnap.size(); // руки нет — шаги нечему снимать
                                // 1.0.70 (D70-1 б): окно пусто — потерянные seq не держат план вечно
                                frozenTrioSeqs.clear();
                                frozenRefreezeOnce = false;
                                lastSolvedWindowSig = null;
                                clearMarkerSnap("window-empty");
                                return;
                            }
                            // 1.0.70 (D70-1): окно ушло на другую руку (ни один seq заморозки не в окне) — заморозка снимается
                            java.util.Set<Integer> winSeqs = parseTrioSeqs(windowSigSnap);
                            if (!frozenTrioSeqs.isEmpty() && java.util.Collections.disjoint(winSeqs, frozenTrioSeqs)) {
                                frozenTrioSeqs.clear();
                                clearMarkerSnap("new-hand");
                            }
                            if (!frozenTrioSeqs.isEmpty() && replayHandledSeqs.containsAll(frozenTrioSeqs)) {
                                clearMarkerSnap("consumed");
                            }
                            // 1.0.70 (D70-1 гейт): замороженное трио не досчитано — solve запрещён полностью (trioNew и replanAfterReplay)
                            boolean frozenActive = !frozenTrioSeqs.isEmpty() && !replayHandledSeqs.containsAll(frozenTrioSeqs);
                            if (frozenActive) {
                                trioNew = false;
                                replanAfterReplay = false;
                            } else if (frozenRefreezeOnce && windowSizeSnap == 3) {
                                trioNew = true; // 1.0.70 (D70-1 г): один разрешённый пересчёт после baselineAdopt
                            }
                            if (!st.sessionActive) {
                                // 1.0.66 (п.1): до «Начать» план не считаем и решённость окна не помечаем
                                solveAllowed(st);
                                return;
                            }
                            if (waits == null || waits.isEmpty()) {
                                // 1.0.88: пустая рука — solve, заморозка, маркеры и строка ПЛАН пропускаются целиком
                            } else if (trioNew || replanAfterReplay) {
                                int tgt = (scfg != null) ? scfg.targetScore : 0;
                                long t0 = System.nanoTime();
                                st.lastSolveWaits = waits; // 1.0.66 (п.3)
                                st.lastPlan = SolverEngine.solveBestPlan(
                                        st.cells, waits, st.curScore, tgt, st.mode, st.stageNo, false,
                                        resolveFutureQueueFromTraffic(st)
                                );
                                if (TrafficState.windowSize() == 3) st.scoreMismatchWarning = ""; // 1.0.88: полное трио решено — баннер руки снимаем
                                long ms = (System.nanoTime() - t0) / 1_000_000L;
                                logPlanLine(st, st.mode, lastBoardSource, st.lastPlan, ms);
                                lastSolvedWindowSig = windowSigSnap;
                                if (!trioNew) freezeTrioAtSolve(windowSigSnap, "traffic"); // 1.0.72: первый solve окна заморожен
                                captureMarkerSnap(st.lastPlan, "traffic", windowSigSnap);
                                handledPlaceCount = placeSnap.size(); // шаги этой руки уже учтены свежим планом
                                if (trioNew) {
                                    // 1.0.70 (D70-1 1): заморозка трио — seq окна на момент solve
                                    frozenTrioSeqs.clear();
                                    frozenTrioSeqs.addAll(winSeqs);
                                    frozenRefreezeOnce = false;
                                    consumedSeqs.clear();
                                    for (Integer fs : frozenTrioSeqs) if (replayHandledSeqs.contains(fs)) consumedSeqs.add(fs);
                                    StringBuilder fsb = new StringBuilder("[");
                                    boolean fFirst = true;
                                    for (Integer fs : new java.util.TreeSet<>(frozenTrioSeqs)) {
                                        if (!fFirst) fsb.append(',');
                                        fsb.append(fs);
                                        fFirst = false;
                                    }
                                    fsb.append(']');
                                    st.enqueueLogEvent("save", "ТРАФИК", "ПЛАН frozen trio seqs=" + fsb, null, false);
                                } else {
                                    consumedSeqs.clear();
                                    consumedSeqs.addAll(replayHandledSeqs); // только реально применённые replay ID
                                }
                            } else {
                                // сжатие окна внутри руки: снимаем с текущего плана сделанные шаги
                                boolean stepped = false;
                                // G2(а): фильтр по consumedSeqs (seq), не по индексу — поздняя вставка не выпадает
                                List<TrafficState.PlaceLogEntry> stepOrder = new ArrayList<>();
                                for (TrafficState.PlaceLogEntry pe : placeSnap) if (pe != null && frozenTrioSeqs.contains(pe.seq) && replayHandledSeqs.contains(pe.seq)) stepOrder.add(pe); // 1.0.70 (D70-1 3) // 1.0.62: step-down только по применённым replay записям
                                // 1.0.62: порядок step-down = порядок прибытия (без сортировки по seq)
                                for (int pi = 0; pi < stepOrder.size(); pi++) {
                                    TrafficState.PlaceLogEntry pr = stepOrder.get(pi);
                                    if (pr == null || st.lastPlan == null) continue;
                                    if (!consumedSeqs.add(pr.seq)) continue; // F7(а): дубль seq — шаг уже снят
                                                    boolean removedHere = SolverEngine.applyPlacedStepDown(st.lastPlan, pr.slotId, pr.layers);
                                    if (removedHere) {
                                        stepped = true;
                                    }
                                    // G5-6: STEPDOWN — seq, слот, источник слота, снят ли шаг, остаток плана, учтено seq
                                    StringBuilder remSb = new StringBuilder("[");
                                    if (st.lastPlan.steps != null) {
                                        for (int ri = 0; ri < st.lastPlan.steps.size(); ri++) {
                                            SolverEngine.StepMove rsm = st.lastPlan.steps.get(ri);
                                            if (ri > 0) remSb.append(",");
                                            remSb.append(rsm != null ? rsm.slotId : 0).append("->#")
                                                    .append(rsm != null ? rsm.targetCellId : 0);
                                        }
                                    }
                                    remSb.append("]");
                                    st.enqueueLogEvent("save", "ТРАФИК", "STEPDOWN seq=" + pr.seq
                                            + " slot=" + pr.slotId + " src=" + (pr.slotFromMap ? "map" : "window")
                                            + " removed=" + removedHere
                                            + " rem=" + remSb
                                            + " consumed=" + consumedSeqs.size(),
                                            null, false);
                                }
                                handledPlaceCount = placeSnap.size();
                                if (!stepped) {
                                    return; // ни solve, ни step-down — скип как в a0bc794 (без refresh меток)
                                }
                                // step-down применён: БЕЗ раннего return — refresh меток ниже пройдёт (3->2->1)
                            }
                        } catch (Throwable t) {
                            st.enqueueLogEvent("save", "ТРАФИК", "solve error: " + t.getMessage(), null, false);
                        }
                    }
                    mainHandler.post(() -> { refreshOverlayUi(); });
                });
            } catch (java.util.concurrent.RejectedExecutionException rej) {
                st.enqueueLogEvent("save", "ТРАФИК", "worker остановлен, solve пропущен", null, false);
            }
        }
        if (changed) {
            try { refreshOverlayUi(); } catch (Throwable ignored) {}
        }
    }

    private void startTrafficCaptureOnce(boolean vpnGranted) {
        if (trafficStarted) return;
        trafficStopLogged = false;
        if (!vpnGranted) {
            TrafficState.reset();
            TrafficState.markStopped();
            AppState.get().enqueueLogEvent("save", "ТРАФИК", "VPN запрещён — работа только по экрану", null, false);
            return;
        }
        trafficStarted = true;
        TrafficState.reset();
        AppState.get().enqueueLogEvent("save", "ТРАФИК", "старт захвата трафика", null, false);
        // G5-1: паспорт сессии — версия, экран, pass, режим, VPN (commit не штампуется — не пишем)
        {
            String verName = "?";
            try {
                verName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Throwable ignored) { }
            AppState sst = AppState.get();
            AppState.get().enqueueLogEvent("save", "ТРАФИК", "SESSION ver=" + verName
                    + " screen=" + realScreenW + "x" + realScreenH
                    + " pass=" + (TrafficState.passId > 0 ? String.valueOf(TrafficState.passId) : "-")
                    + " mode=" + sst.mode + " vpn=on", null, false);
        }
        ru.snowy.traptest.GateDecoder.setCardMasterListener(new ru.snowy.traptest.GateDecoder.CardMasterListener() {
            @Override
            public void onPacket(String dir, String name, byte[] raw) {
                try {
                    String summary = CardMasterParser.dispatch(name, raw, System.currentTimeMillis());
                    String invLog = CardMasterParser.takePendingInventoryLog(); // 1.0.88: инвентарь полей первого battle passId
                    if (invLog != null) AppState.get().enqueueLogEvent("save", "ТРАФИК", invLog, null, false);
                    if (summary != null) {
                        AppState.get().enqueueLogEvent("save", "ТРАФИК", summary, null, false);
                        if (name != null && (name.contains("ViewResp") || name.contains("PlaceResp"))) {
                            final boolean isBattle = name.contains("ViewResp");
                            analysisHandler.post(() -> syncFromTrafficState(isBattle));
                        }
                    }
                } catch (Throwable t) {
                    String msg = "CardMasterParser error: " + t.getMessage();
                    android.util.Log.w("DoubleJoy", msg);
                    AppState.get().enqueueLogEvent("save", "ТРАФИК", msg, null, false);
                }
            }
        });
        try {
            Intent vpn = new Intent(this, ru.snowy.traptest.TunnelService.class);
            vpn.setAction("ru.snowy.traptest.START");
            startService(vpn);
        } catch (Throwable t) {
            String msg = "TunnelService start failed: " + t.getMessage();
            android.util.Log.w("DoubleJoy", msg);
            AppState.get().enqueueLogEvent("save", "ТРАФИК", msg, null, false);
        }
        // F1: автоскан по таймеру удалён — скан этапа/руки только по кнопке «▶ Начать».
    }

    private void stopTrafficCapture() {
        AppState.get().lastPlan = null; // G4(а): стоп захвата — план и метки сбрасываются
        clearMarkerSnap("stop");
        trafficStarted = false;
        ru.snowy.traptest.GateDecoder.setCardMasterListener(null);
        TrafficState.markStopped();
        try {
            // аудит: явный ACTION_STOP дёргает TunnelService.onStartCommand -> stopAll() на control-потоке
            // (закрытие TUN-интерфейса, TProxyStopService, socksServer.stop(), stopSelf),
            // а не только от.unbind сервиса без остановки VPN/hev/SOCKS
            Intent stop = new Intent(this, ru.snowy.traptest.TunnelService.class);
            stop.setAction("ru.snowy.traptest.STOP");
            startService(stop);
            // аудит: stopService с тем же action, что у старта ("ru.snowy.traptest.START");
            // возвращаемый boolean — диагностика в лог «ТРАФИК» на будущее
            Intent stopSvc = new Intent(this, ru.snowy.traptest.TunnelService.class);
            stopSvc.setAction("ru.snowy.traptest.START");
            boolean svcStopped = stopService(stopSvc);
            AppState.get().enqueueLogEvent("save", "ТРАФИК", "stopService вернул " + svcStopped, null, false);
        } catch (Throwable ignored) {}
        if (!trafficStopLogged) {
            trafficStopLogged = true;
            android.util.Log.i("DoubleJoy", "трафик остановлен (плашка закрыта)");
            AppState.get().enqueueLogEvent("save", "ТРАФИК", "трафик остановлен (плашка закрыта)", null, false);
        }
    }
}