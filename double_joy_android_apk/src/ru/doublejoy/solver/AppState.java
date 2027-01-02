package ru.doublejoy.solver;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared live state synchronized between MainActivity (WebView UI) and CaptureOverlayService.
 */
public final class AppState {

    private static final AppState INSTANCE = new AppState();

    public static AppState get() {
        return INSTANCE;
    }

    public int stageNo = 7;
    public int curScore = 0;
    public int rotationDeg = 0;
    /** 1.0.68 (D68-1): реальные W×H кадра, на котором откалибрована screenGeo (смена разрешения → detect). */
    public int geoScreenW = -1, geoScreenH = -1;
    /** 1.0.68 (D68-3): клетки, заполненные со скана без трафика (adopt доски с экрана / approx forceExact). */
    public final java.util.Set<Integer> approxCells = new java.util.HashSet<>();
    public String mode = "balanced";
    public SolverEngine.CellState[] cells;
    // 1.0.99: доска загружена из файла сохранения (ИМПОРТ); сбрасывается после первого использования в buildBoardFromTraffic() и в resetReplayState().
    public volatile boolean boardImportedFromFile = false;
    public Map<Integer, List<SolverEngine.Layer>> waits = new HashMap<>();
    public SolverEngine.Calibration userCalibration;
    public Map<Integer, int[]> customPalette = new HashMap<>();
    public SolverEngine.SolvePlan lastPlan;
    /** 1.0.66 (п.1): сессия уровня («Начать») активна — план/маркеры считаются только тогда. */
    public volatile boolean sessionActive = false;
    /** 1.0.66 (п.3): waits, с которыми посчитан последний план — карточки панели строятся из них. */
    public Map<Integer, List<SolverEngine.Layer>> lastSolveWaits = null;
    public SolverEngine.BoardDiffResult pendingDiffResult;
    public SolverEngine.ScreenBoardGeometry screenGeo;
    public int overlayDisplayMode = 0; // 0 = Combo (AR + Bottom Strip), 1 = AR Only, 2 = Top Dock Only
    public boolean overlayStripSortByStep = false; // false = Mode A (over own stack), true = Mode B (Step 1->2->3)
    public int inspectedOverlayCellId = -1;
    public String dismissedModeAdviceKey = "";
    public boolean justScannedStage = true;
    public long stateSeq = 1L;
    public String scoreMismatchWarning = "";
    public boolean useHintsInCalc = false;
    // Инвентарь бустеров игрока по скрину: -1 = панель не распознана, 0 = бустера нет
    public int boostHammer = -1;
    public int boostMove = -1;
    public int boostRefresh = -1;
    public synchronized void setBoosters(int hammer, int move, int refresh) {
        boostHammer = hammer;
        boostMove = move;
        boostRefresh = refresh;
    }
    public boolean saveUiScreenshots = false;
    public final List<JSONObject> pendingLogQueue = new ArrayList<>();
    private java.io.File sessionLogDir;
    private java.io.File activeLogFile;
    private int activeLogStage = -1;
    private int activeLogSeq = 0;
    private static final int MAX_SESSION_LOG_FILES = 10;

    // Frame-to-frame pixel-delta filter state
    public int[] prevFrameArgb;
    public int prevFrameW;
    public int prevFrameH;
    public boolean hasPrevFrame;
    public final List<SolverEngine.CausalHistoryStep> causalHistory = new ArrayList<>();
    public String lastScreenshotDataUri;
    public JSONObject lastCvAnalysisJson;
    public boolean hasPendingNativeUpdate = false;
    /** 1.0.107: в файл сессии дописана строка лога — нужно отправить в WebView logFileCount. */
    public volatile boolean logFileDirty = false;

    public synchronized void pushCausalHistoryStep(SolverEngine.CausalHistoryStep step) {
        if (step == null) return;
        causalHistory.add(step);
        while (causalHistory.size() > 24) {
            causalHistory.remove(0);
        }
    }

    private AppState() {
        waits.put(1, new ArrayList<>());
        waits.put(2, new ArrayList<>());
        waits.put(3, new ArrayList<>());
    }

    public synchronized void ensureInitialized(Context ctx) {
        initLogDir(ctx);
        if (cells == null) {
            Map<Integer, SolverEngine.StageCfg> map = SolverEngine.getStages(ctx);
            SolverEngine.StageCfg stg = map.containsKey(stageNo) ? map.get(stageNo) : map.get(1);
            if (stg != null) {
                cells = SolverEngine.createStageBoard(stg, curScore);
                approxCells.clear(); // 1.0.68 D68-3
            }
        }
    }

    public synchronized void changeStage(Context ctx, int newStageNo) {
        initLogDir(ctx);
        Map<Integer, SolverEngine.StageCfg> map = SolverEngine.getStages(ctx);
        if (newStageNo < 1) newStageNo = 16;
        if (newStageNo > 16) newStageNo = 1;
        stageNo = newStageNo;
        curScore = 0;
        rotationDeg = 0;
        userCalibration = null;
        screenGeo = null;
        inspectedOverlayCellId = -1;
        dismissedModeAdviceKey = "";
        justScannedStage = true;
        scoreMismatchWarning = "";
        stateSeq++;
        // Reset frame-delta keeper on stage change (geometry changes)
        prevFrameArgb = null;
        hasPrevFrame = false;
        SolverEngine.StageCfg stg = map.get(stageNo);
        if (stg != null) {
            cells = SolverEngine.createStageBoard(stg, 0);
            approxCells.clear(); // 1.0.68 D68-3
        }
        waits.put(1, new ArrayList<>());
        waits.put(2, new ArrayList<>());
        waits.put(3, new ArrayList<>());
        lastPlan = null;
        pendingDiffResult = null;
        causalHistory.clear();
        enqueueLogEvent(
                "save",
                "ЭТАП",
                "🔄 Загружен Этап " + stageNo + " (цель " + (stg != null ? stg.targetScore : 0) + ", Счёт 0)",
                null,
                true
        );
        hasPendingNativeUpdate = true;
    }

    public synchronized JSONObject buildCurrentSnapshotJson() {
        JSONObject snap = new JSONObject();
        try {
            snap.put("version", 1);
            snap.put("stateSeq", stateSeq);
            snap.put("stageNo", stageNo);
            snap.put("curScore", curScore);
            snap.put("rotationDeg", rotationDeg);

            JSONObject cellsMap = new JSONObject();
            if (cells != null) {
                for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                    SolverEngine.CellState cs = cells[cid];
                    if (cs != null && cs.exist == 1) {
                        JSONArray la = new JSONArray();
                        for (SolverEngine.Layer l : cs.layers) {
                            JSONObject lo = new JSONObject();
                            lo.put("colour", l.colour);
                            lo.put("count", l.count);
                            la.put(lo);
                        }
                        JSONObject cellObj = new JSONObject();
                        cellObj.put("cellId", cid);
                        cellObj.put("exist", 1);
                        cellObj.put("lockScore", cs.lockScore);
                        cellObj.put("lockCardScore", cs.lockCardScore);
                        cellObj.put("layers", la);
                        cellsMap.put(String.valueOf(cid), cellObj);
                    }
                }
            }
            snap.put("cells", cellsMap);

            JSONObject waitsMap = new JSONObject();
            for (int sid = 1; sid <= 3; sid++) {
                JSONArray la = new JSONArray();
                List<SolverEngine.Layer> wl = waits.get(sid);
                if (wl != null) {
                    for (SolverEngine.Layer l : wl) {
                        JSONObject lo = new JSONObject();
                        lo.put("colour", l.colour);
                        lo.put("count", l.count);
                        la.put(lo);
                    }
                }
                waitsMap.put(String.valueOf(sid), la);
            }
            snap.put("waits", waitsMap);
        } catch (Exception ignored) {}
        return snap;
    }

    public synchronized void enqueueLogEvent(
            String cat,
            String tag,
            String html,
            List<String> subLines,
            boolean withCheckpoint
    ) {
        enqueueLogEvent(cat, tag, html, subLines, withCheckpoint, null);
    }

    public synchronized void enqueueLogEvent(
            String cat,
            String tag,
            String html,
            List<String> subLines,
            boolean withCheckpoint,
            String screenId
    ) {
        enqueueLogEvent(cat, tag, html, subLines, withCheckpoint, screenId, null);
    }

    public synchronized void enqueueLogEvent(
            String cat,
            String tag,
            String html,
            List<String> subLines,
            boolean withCheckpoint,
            String screenId,
            String uiScreenId
    ) {
        if (html == null || html.isEmpty()) return;
        try {
            Date now = new Date();
            String fullTs = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now);
            String shortTime = new SimpleDateFormat("HH:mm:ss", Locale.US).format(now);

            JSONObject le = new JSONObject();
            le.put("cat", cat != null ? cat : "cv");
            le.put("tag", tag != null ? tag : "ИНФО");
            le.put("time", shortTime);
            le.put("fullTs", fullTs);
            le.put("html", html);
            le.put("plain", html.replaceAll("<[^>]+>", ""));
            if (screenId != null && !screenId.isEmpty()) {
                le.put("screenId", screenId);
            }
            if (uiScreenId != null && !uiScreenId.isEmpty()) {
                le.put("uiScreenId", uiScreenId);
            }
            if (subLines != null && !subLines.isEmpty()) {
                JSONArray sh = new JSONArray();
                JSONArray sp = new JSONArray();
                for (String s : subLines) {
                    sh.put(s);
                    sp.put(s.replaceAll("<[^>]+>", ""));
                }
                le.put("subLinesHtml", sh);
                le.put("subLinesPlain", sp);
            }
            if (withCheckpoint) {
                le.put("checkpointSnapshot", buildCurrentSnapshotJson());
            }
            appendLogLineToFile(fullTs,
                    tag != null ? tag : "ИНФО",
                    html.replaceAll("<[^>]+>", ""),
                    subLines);
            logFileDirty = true;
        } catch (Exception ignored) {}
    }

    private synchronized void initLogDir(Context ctx) {
        if (sessionLogDir == null && ctx != null) {
            Context appCtx = ctx.getApplicationContext();
            if (appCtx != null) {
                sessionLogDir = new java.io.File(appCtx.getFilesDir(), "session_logs");
            }
        }
    }

    public synchronized java.io.File getActiveLogFile() {
        return activeLogFile;
    }

    private void rotateOldLogFiles() {
        try {
            if (sessionLogDir == null) return;
            java.io.File[] files = sessionLogDir.listFiles();
            if (files == null || files.length <= MAX_SESSION_LOG_FILES) return;
            java.util.Arrays.sort(files, new java.util.Comparator<java.io.File>() {
                @Override public int compare(java.io.File a, java.io.File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            });
            int removeCount = files.length - MAX_SESSION_LOG_FILES;
            for (int i = 0; i < removeCount; i++) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        } catch (Exception ignored) {}
    }

    private void appendLogLineToFile(String fullTs, String tag, String plain, List<String> subLines) {
        if (sessionLogDir == null) return;
        try {
            if (!sessionLogDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                sessionLogDir.mkdirs();
            }
            if (activeLogFile == null || activeLogStage != stageNo) {
                String fileTs = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                activeLogStage = stageNo;
                activeLogSeq = 0;
                activeLogFile = new java.io.File(sessionLogDir,
                        "session_stage" + stageNo + "_" + fileTs + ".log");
                rotateOldLogFiles();
            }
            activeLogSeq++;
            StringBuilder out = new StringBuilder(256);
            out.append('[').append(fullTs).append("] [#").append(activeLogSeq)
                    .append("] [").append(tag).append("] ").append(plain).append('\n');
            if (subLines != null && !subLines.isEmpty()) {
                for (String s : subLines) {
                    if (s == null) continue;
                    out.append("    ").append(s.replaceAll("<[^>]+>", "")).append('\n');
                }
            }
            try (java.io.BufferedWriter bw = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(
                            new java.io.FileOutputStream(activeLogFile, true),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                bw.write(out.toString());
            }
        } catch (Exception ignored) {}
    }

    public synchronized int applySelectedPendingDiffs(Context ctx) {
        return applySelectedPendingDiffs(ctx, java.util.Collections.<Integer>emptySet());
    }

    /**
     * @param serverCovered F10: клетки, известные серверу (placeLog/placedHands); для них вижн-срез
     *                       сливается через SolverEngine.mergeVisionIntoServerCell, а не затирает слои.
     */
    // G5-4: счётчики последнего применения сверки (для строки SVERKA)
    public int lastApplySkipServer = 0, lastApplySkipGeo = 0;

    public synchronized int applySelectedPendingDiffs(Context ctx, java.util.Set<Integer> serverCovered) {
        return applySelectedPendingDiffs(ctx, serverCovered, false);
    }

    /** 1.0.62 (4/4): forceExactSelected — «Привести к игре»: выбранные диффы копируют d.gameLayers точно, без merge. */
    public int lastApplySelected = 0, lastApplyChanged = 0;

    public synchronized int applySelectedPendingDiffs(Context ctx, java.util.Set<Integer> serverCovered, boolean forceExactSelected) {
        return applySelectedPendingDiffs(ctx, serverCovered, forceExactSelected, null);
    }

    /** 1.0.63: счётчики и WARN-строки forceExact (count берём из трафика, скан подтверждает занятость). */
    public int lastApplyTraffic = 0, lastApplyApprox = 0;
    /** 1.0.69 (D69-2а): клетки forceExact, записанные не так, как намеревалась ветка applyForceExactCell. */
    public int lastApplyVerifyFailed = 0;
    /** 1.0.69 (D69-2а): намеренный результат последней forceExact-клетки (фиксируется до перезаписи). */
    private List<SolverEngine.Layer> forceIntended = null;
    public final List<String> lastApplyWarns = new ArrayList<>();
    /** 1.0.65: калибровочные пары traffic-клеток «#N scan=X traffic=Y» (одна строка лога на adopt). */
    public final List<String> lastApplyCalib = new ArrayList<>();

    private static List<SolverEngine.Layer> copyLayers(List<SolverEngine.Layer> src) {
        List<SolverEngine.Layer> out = new ArrayList<>();
        if (src != null) for (SolverEngine.Layer l : src) if (l != null) out.add(l.copy());
        return out;
    }

    private static int sumCount(List<SolverEngine.Layer> ls) {
        int s = 0;
        for (SolverEngine.Layer l : ls) s += l.count;
        return s;
    }

    private static java.util.Set<Integer> colourSet(List<SolverEngine.Layer> ls) {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        for (SolverEngine.Layer l : ls) out.add(l.colour);
        return out;
    }

    /**
     * 1.0.63 forceExact: слои клетки = трафиковые (для клеток replay — текущая модель, она собрана из трафика;
     * иначе последняя применённая запись placeLog). Скан без трафика копируется как есть и помечается approx.
     * Возвращает пометку для строки лога клетки.
     */
    private String applyForceExactCell(SolverEngine.CellDiff d, SolverEngine.CellState cs, boolean covered,
                                       Map<Integer, List<SolverEngine.Layer>> trafficByCell,
                                       java.util.Set<Integer> warnedCount, java.util.Set<Integer> warnedColour) {
        int cid = d.cellId;
        List<SolverEngine.Layer> traffic = null;
        if (covered && !cs.layers.isEmpty()) {
            traffic = copyLayers(cs.layers);
        } else if (trafficByCell != null && trafficByCell.containsKey(cid)) {
            traffic = copyLayers(trafficByCell.get(cid));
        }
        boolean trafficOk = traffic != null && !traffic.isEmpty();
        cs.layers.clear();
        if (d.gameLayers == null || d.gameLayers.isEmpty()) {
            forceIntended = new ArrayList<>(); // 1.0.69 D69-2а: скан пуст → намерено пусто
            approxCells.remove(cid); // 1.0.68 D68-3
            // скан: клетка пуста — занятость подтверждает скан
            return trafficOk ? " (скан пусто, трафик не применён)" : "";
        }
        int scanTotal = sumCount(d.gameLayers);
        if (trafficOk) {
            boolean colourMismatch = !colourSet(d.gameLayers).equals(colourSet(traffic));
            int trafTotal = sumCount(traffic);
            if (colourMismatch && warnedColour.add(cid)) {
                lastApplyWarns.add("SVERKA WARN: цвет скан≠трафик cell=" + cid
                        + " scan=" + SolverEngine.formatLayersPlain(d.gameLayers)
                        + " traffic=" + SolverEngine.formatLayersPlain(traffic)
                        + (d.occludedHint ? " → трафик (перекрыта)" : " → скан"));
            }
            if (scanTotal != trafTotal) lastApplyCalib.add("#" + cid + " scan=" + scanTotal + " traffic=" + trafTotal);
            if (scanTotal > trafTotal && warnedCount.add(cid)) {
                lastApplyWarns.add("ADOPT scanCount>traffic: cell=" + cid + " scan=" + scanTotal + " traffic=" + trafTotal);
            }
            // 1.0.82: на НЕперекрытой клетке при расхождении цвета или большей высоте скана
            // кнопка «Привести к игре» обязана применить скан, а не вернуть залипший трафик.
            if (!d.occludedHint && (colourMismatch || scanTotal > trafTotal)) {
                for (SolverEngine.Layer l : d.gameLayers) cs.layers.add(l.copy());
                forceIntended = copyLayers(d.gameLayers);
                approxCells.add(cid);
                lastApplyApprox++;
                return " (скан применён поверх трафика)";
            }
            cs.layers.addAll(traffic);
            forceIntended = copyLayers(traffic); // 1.0.69 D69-2а: намерено — трафик
            approxCells.remove(cid); // 1.0.68 D68-3: трафик перезаписал approx
            lastApplyTraffic++;
            return "";
        }
        if (scanTotal > 6 && warnedCount.add(cid)) {
            lastApplyWarns.add("ADOPT scanCount>traffic: cell=" + cid + " scan=" + scanTotal + " traffic=0");
        }
        for (SolverEngine.Layer l : d.gameLayers) cs.layers.add(l.copy());
        forceIntended = copyLayers(d.gameLayers); // 1.0.69 D69-2а: намерено — скан (approx)
        approxCells.add(cid); // 1.0.68 D68-3: approx-ветка — клетка со скана без трафика
        lastApplyApprox++;
        return " (approx: скан-count без трафика)";
    }

    public synchronized int applySelectedPendingDiffs(Context ctx, java.util.Set<Integer> serverCovered, boolean forceExactSelected,
                                                      Map<Integer, List<SolverEngine.Layer>> trafficByCell) {
        lastApplySkipServer = 0;
        lastApplySkipGeo = 0;
        lastApplySelected = 0;
        lastApplyChanged = 0;
        lastApplyTraffic = 0;
        lastApplyApprox = 0;
        lastApplyVerifyFailed = 0; // 1.0.69 D69-2а
        lastApplyWarns.clear();
        lastApplyCalib.clear();
        java.util.Set<Integer> warnedCount = new java.util.HashSet<>();
        java.util.Set<Integer> warnedColour = new java.util.HashSet<>();
        ensureInitialized(ctx);
        if (pendingDiffResult == null) return 0;
        // 1.0.68 (D68-1): cellId диффа — в системе ротации скана; применять только при совпадении с текущей ротацией
        if (pendingDiffResult.rotationDeg != rotationDeg) {
            enqueueLogEvent("cv", "СВЕРКА", "применение отменено: ротация диффа " + pendingDiffResult.rotationDeg
                    + " ≠ текущая " + rotationDeg + " — пересканируйте", null, false);
            return 0;
        }
        Map<Integer, SolverEngine.StageCfg> map = SolverEngine.getStages(ctx);
        SolverEngine.StageCfg stg = map.containsKey(stageNo) ? map.get(stageNo) : map.get(1);

        int applied = 0;
        List<String> subLines = new ArrayList<>();
        // F10: клетки, известные серверу (placeLog/placedHands), вижн не затирает — см. mergeVisionIntoServerCell
        for (SolverEngine.CellDiff d : pendingDiffResult.diffs) {
            if (!d.selected) continue;
            lastApplySelected++;
            if (d.cellId >= 1 && d.cellId <= SolverEngine.MAX_POS_COUNT && cells[d.cellId] != null && cells[d.cellId].exist == 1) {
                String beforeStr = SolverEngine.formatLayersPlain(cells[d.cellId].layers);
                // G3: без калиброванной геометрии вижн-срез не доверяем — занятая серверная клетка покрыта
                boolean geoUncalibrated = screenGeo == null || !screenGeo.calibratedFromScreen;
                boolean serverOccupied = !cells[d.cellId].layers.isEmpty();
                String forceNote = "";
                List<SolverEngine.Layer> intendedNow = null; // 1.0.69 D69-2а
                if (forceExactSelected) {
                    forceIntended = null;
                    forceNote = applyForceExactCell(d, cells[d.cellId], serverCovered.contains(d.cellId),
                            trafficByCell, warnedCount, warnedColour);
                    intendedNow = forceIntended;
                } else if (serverCovered.contains(d.cellId) || (geoUncalibrated && serverOccupied)) {
                    if (serverCovered.contains(d.cellId)) lastApplySkipServer++;
                    else lastApplySkipGeo++;
                    List<SolverEngine.Layer> merged = SolverEngine.mergeVisionIntoServerCell(cells[d.cellId].layers, d.gameLayers);
                    cells[d.cellId].layers.clear();
                    cells[d.cellId].layers.addAll(merged);
                } else {
                    cells[d.cellId].layers.clear();
                    for (SolverEngine.Layer l : d.gameLayers) {
                        cells[d.cellId].layers.add(l.copy());
                    }
                    // 1.0.68 (D68-3): adopt занятой скан-клетки без трафика → approx
                    if (cells[d.cellId].layers.isEmpty()) approxCells.remove(d.cellId); else approxCells.add(d.cellId);
                }
                cells[d.cellId].normalize();
                if (intendedNow != null) {
                    // 1.0.69 (D69-2а): сверка записанного с намеренным (оба нормализованы одинаково)
                    SolverEngine.CellState want = new SolverEngine.CellState(d.cellId, 1);
                    want.layers = copyLayers(intendedNow);
                    want.normalize();
                    if (!SolverEngine.layersEqual(cells[d.cellId].layers, want.layers)) {
                        lastApplyVerifyFailed++;
                        lastApplyWarns.add("SVERKA verify: cell=" + d.cellId + " want="
                                + SolverEngine.formatLayersPlain(want.layers) + " got="
                                + SolverEngine.formatLayersPlain(cells[d.cellId].layers));
                    }
                }
                String afterStr = SolverEngine.formatLayersPlain(cells[d.cellId].layers);
                if (!beforeStr.equals(afterStr)) lastApplyChanged++;
                subLines.add("• Клетка #" + d.cellId + ": " + beforeStr + " → " + afterStr + forceNote);
                applied++;
            } else if (forceExactSelected) {
                lastApplyVerifyFailed++; // 1.0.69 (D69-2а): выбранная клетка вне диапазона / не существует
            }
        }
        if (pendingDiffResult.detectedScore >= 0) {
            curScore = pendingDiffResult.detectedScore;
            for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                SolverEngine.CellState cs = cells[cid];
                if (cs != null && cs.exist == 1) {
                    if (cs.lockScore > 0 && curScore >= cs.lockScore) cs.lockScore = 0;
                    if (cs.lockCardScore > 0 && curScore >= cs.lockCardScore) cs.lockCardScore = 0;
                }
            }
        }
        if (pendingDiffResult.scannedWaits != null && !pendingDiffResult.scannedWaits.isEmpty()) {
            boolean anyWait = false;
            for (int sid = 1; sid <= 3; sid++) {
                List<SolverEngine.Layer> wl = pendingDiffResult.scannedWaits.get(sid);
                if (wl != null && !wl.isEmpty()) { anyWait = true; break; }
            }
            if (anyWait) {
                for (int sid = 1; sid <= 3; sid++) {
                    List<SolverEngine.Layer> wl = pendingDiffResult.scannedWaits.get(sid);
                    List<SolverEngine.Layer> copy = new ArrayList<>();
                    if (wl != null) for (SolverEngine.Layer l : wl) copy.add(l.copy());
                    waits.put(sid, copy);
                }
            }
        }

        int anglesCount = pendingDiffResult.scannedAngles != null ? Math.max(1, pendingDiffResult.scannedAngles.size()) : 1;
        String diffScreenId = pendingDiffResult.lastScreenId;
        String diffUiScreenId = pendingDiffResult.uiScreenId;
        SolverEngine.VisionOutput latestVo = pendingDiffResult.latestVisionOutput;
        int latestRot = pendingDiffResult.rotationDeg;
        String diagNote = pendingDiffResult.causalDiagnosisRu != null ? pendingDiffResult.causalDiagnosisRu : "";
        if (!diagNote.isEmpty()) {
            subLines.add(0, diagNote);
        }
        pendingDiffResult = null;
        scoreMismatchWarning = "";
        stateSeq++;
        if (stg != null && sessionActive) {
            lastSolveWaits = waits;
            lastPlan = SolverEngine.solveBestPlan(cells, waits, curScore, stg.targetScore, mode, stageNo, false);
        }
        pushCausalHistoryStep(SolverEngine.CausalHistoryStep.fromVision(
                (int) stateSeq, "СВЕРКА", curScore, curScore, curScore,
                cells, cells, waits, lastPlan, latestVo, latestRot
        ));
        enqueueLogEvent(
                "cv",
                "СВЕРКА",
                "🔍 Утверждена синхронизация поля с игрой (Этап " + stageNo + ", Счёт " + curScore
                        + (rotationDeg != 0 ? (", ракурс " + rotationDeg + "°") : "")
                        + (anglesCount > 1 ? (", ракурсов: " + anglesCount) : "")
                        + ", изменено клеток: <b>" + applied + "</b>)",
                subLines,
                true,
                diffScreenId,
                diffUiScreenId
        );
        hasPendingNativeUpdate = true;
        return applied;
    }

    public synchronized void discardPendingDiffs() {
        pendingDiffResult = null;
        stateSeq++;
        hasPendingNativeUpdate = true;
    }

    public synchronized void setUseHintsInCalc(boolean value) {
        useHintsInCalc = value;
    }

    public synchronized void setSaveUiScreenshots(boolean value) {
        saveUiScreenshots = value;
    }

    public synchronized String formatBoardSummaryPlain() {
        if (cells == null) return "пусто";
        StringBuilder sb = new StringBuilder();
        int occ = 0, emp = 0;
        for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
            SolverEngine.CellState cs = cells[cid];
            if (cs == null || cs.exist != 1) continue;
            if (cs.isEmptyPlaceable()) emp++;
            else if (!cs.isLocked() && cs.hasBlocks()) {
                if (occ > 0) sb.append(", ");
                sb.append("#").append(cid).append("(").append(SolverEngine.formatLayersPlain(cs.layers)).append(")");
                occ++;
            }
        }
        return "Стопок: " + occ + ", Пусто: " + emp + (occ > 0 ? " | " + sb.toString() : "");
    }

    public synchronized void applyLastPlanMoves() {
        if (lastPlan == null || lastPlan.steps == null || lastPlan.steps.isEmpty()) return;
        SolverEngine.StepMove last = lastPlan.steps.get(lastPlan.steps.size() - 1);
        if (last.boardAfter != null) {
            cells = SolverEngine.cloneBoard(last.boardAfter);
            curScore = last.scoreAfter;
        }
        for (SolverEngine.StepMove sm : lastPlan.steps) {
            waits.put(sm.slotId, new ArrayList<>());
        }
        lastPlan = null;
        stateSeq++;
        hasPendingNativeUpdate = true;
    }

    public void updateFromWebJson(Context ctx, String jsonStr) {
        ensureInitialized(ctx);
        try {
            JSONObject obj = new JSONObject(jsonStr);
            // ── Фаза 1 (аудит: solve вне synchronized(AppState)): разбор JSON в локальные объекты без монитора ──
            final int defStageNo, defScore, defRotation;
            final String defMode;
            synchronized (this) {
                defStageNo = stageNo;
                defScore = curScore;
                defRotation = rotationDeg;
                defMode = mode;
            }
            int newStage = obj.optInt("stageNo", defStageNo);
            int newScore = Math.max(0, obj.optInt("curScore", defScore));
            int newRotation = obj.optInt("rotationDeg", defRotation);
            String newMode = obj.optString("mode", defMode);

            Map<Integer, SolverEngine.StageCfg> map = SolverEngine.getStages(ctx);
            SolverEngine.StageCfg stg = map.containsKey(newStage) ? map.get(newStage) : map.get(1);
            SolverEngine.CellState[] newCells = SolverEngine.createStageBoard(stg, newScore);

            JSONObject cellsObj = obj.optJSONObject("cells");
            if (cellsObj != null) {
                Iterator<String> keys = cellsObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    int cid;
                    try {
                        cid = Integer.parseInt(k);
                    } catch (NumberFormatException nfe) {
                        continue;
                    }
                    if (cid >= 1 && cid <= SolverEngine.MAX_POS_COUNT && newCells[cid] != null && newCells[cid].exist == 1) {
                        // Support BOTH { cellId, layers: [...] } object format from solver.html AND raw [...] array
                        JSONArray arr = cellsObj.optJSONArray(k);
                        if (arr == null) {
                            JSONObject cellWrap = cellsObj.optJSONObject(k);
                            if (cellWrap != null) {
                                arr = cellWrap.optJSONArray("layers");
                            }
                        }
                        newCells[cid].layers.clear();
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject lo = arr.optJSONObject(i);
                                if (lo != null) {
                                    newCells[cid].layers.add(new SolverEngine.Layer(lo.getInt("colour"), lo.getInt("count")));
                                }
                            }
                        }
                        newCells[cid].normalize();
                    }
                }
            }

            Map<Integer, List<SolverEngine.Layer>> newWaits = null;
            JSONObject waitsObj = obj.optJSONObject("waits");
            if (waitsObj != null) {
                newWaits = new HashMap<>();
                for (int sid = 1; sid <= 3; sid++) {
                    JSONArray arr = waitsObj.optJSONArray(String.valueOf(sid));
                    List<SolverEngine.Layer> list = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject lo = arr.optJSONObject(i);
                            if (lo != null) {
                                list.add(new SolverEngine.Layer(lo.getInt("colour"), lo.getInt("count")));
                            }
                        }
                    }
                    newWaits.put(sid, list);
                }
            }

            boolean clearPendingDiff = obj.optBoolean("clearPendingDiff", false);

            SolverEngine.Calibration newCal = null;
            JSONObject calObj = obj.optJSONObject("calibration");
            if (calObj != null && calObj.has("scaleX")) {
                newCal = new SolverEngine.Calibration();
                newCal.centerX = calObj.getDouble("centerX");
                newCal.centerY = calObj.getDouble("centerY");
                newCal.scaleX = calObj.getDouble("scaleX");
                newCal.scaleY = calObj.getDouble("scaleY");
                newCal.trayY = calObj.getDouble("trayY");
                newCal.traySpanX = calObj.optDouble("traySpanX", 0.255);
            }

            Map<Integer, int[]> newPalette = null;
            JSONObject palObj = obj.optJSONObject("customPalette");
            if (palObj != null) {
                newPalette = new HashMap<>();
                Iterator<String> pk = palObj.keys();
                while (pk.hasNext()) {
                    String k = pk.next();
                    JSONArray rgb = palObj.optJSONArray(k);
                    if (rgb != null && rgb.length() >= 3) {
                        newPalette.put(Integer.parseInt(k), new int[]{rgb.getInt(0), rgb.getInt(1), rgb.getInt(2)});
                    }
                }
            }

            // ── Фаза 2: проверки устаревания + присвоение состояния под монитором, захват входов solve ──
            final SolverEngine.CellState[] capturedCells;
            final Map<Integer, List<SolverEngine.Layer>> capturedWaits;
            final int curScoreVal, stgTarget, stageNoVal;
            final String modeVal;
            final boolean justScannedVal;
            final long seqAfterIncrement;
            synchronized (this) {
                // Reject delayed/stale WebView background echoes if native overlay state has advanced!
                long baseSeq = obj.optLong("baseStateSeq", -1L);
                if (baseSeq >= 0 && baseSeq < stateSeq) {
                    return;
                }
                if (hasPendingNativeUpdate && !obj.optBoolean("forceUserEdit", false)) {
                    return;
                }
                scoreMismatchWarning = "";
                stateSeq++;
                rotationDeg = newRotation;
                mode = newMode;
                stageNo = stg.stageNo;
                curScore = newScore;
                cells = newCells;
                if (newWaits != null) {
                    waits.clear();
                    waits.putAll(newWaits);
                }
                if (clearPendingDiff) {
                    pendingDiffResult = null;
                }
                if (newCal != null) {
                    userCalibration = newCal;
                }
                customPalette.clear();
                if (newPalette != null) {
                    customPalette.putAll(newPalette);
                }
                capturedCells = cells;
                capturedWaits = new HashMap<>(waits);
                curScoreVal = curScore;
                stgTarget = stg.targetScore;
                stageNoVal = stageNo;
                modeVal = mode;
                justScannedVal = justScannedStage;
                seqAfterIncrement = stateSeq;
            }

            // ── Фаза 3: solve вне монитора ──
            // Recompute best plan so floating overlay mini-map & moves stay 1:1 in sync with manual board edits
            SolverEngine.SolvePlan plan = SolverEngine.solveBestPlan(capturedCells, capturedWaits, curScoreVal, stgTarget, modeVal, stageNoVal, justScannedVal);

            // ── Фаза 4: план пишется только если не пришло более свежее редактирование ──
            synchronized (this) {
                if (stateSeq == seqAfterIncrement && sessionActive) {
                    lastSolveWaits = capturedWaits;
                    lastPlan = plan;
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public String solveWebJson(Context ctx, String jsonStr) {
        ensureInitialized(ctx);
        try {
            JSONObject obj = new JSONObject(jsonStr);
            // аудит: дефолты одним коротким снимком монитора; solvePlansToJson — вне synchronized(AppState)
            final int defStageNo, defScore;
            final String defMode;
            synchronized (this) {
                defStageNo = stageNo;
                defScore = curScore;
                defMode = mode;
            }
            int stgNo = obj.optInt("stageNo", defStageNo);
            int reqScore = Math.max(0, obj.optInt("curScore", defScore));
            String reqMode = obj.optString("mode", defMode);
            int topK = Math.max(1, Math.min(5, obj.optInt("topK", 3)));

            Map<Integer, SolverEngine.StageCfg> map = SolverEngine.getStages(ctx);
            SolverEngine.StageCfg stg = map.containsKey(stgNo) ? map.get(stgNo) : map.get(1);
            SolverEngine.CellState[] tmpCells = SolverEngine.createStageBoard(stg, reqScore);

            JSONObject cellsObj = obj.optJSONObject("cells");
            if (cellsObj != null) {
                Iterator<String> keys = cellsObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    int cid;
                    try { cid = Integer.parseInt(k); } catch (NumberFormatException nfe) { continue; }
                    if (cid >= 1 && cid <= SolverEngine.MAX_POS_COUNT && tmpCells[cid] != null && tmpCells[cid].exist == 1) {
                        JSONArray arr = cellsObj.optJSONArray(k);
                        if (arr == null) {
                            JSONObject cellWrap = cellsObj.optJSONObject(k);
                            if (cellWrap != null) {
                                arr = cellWrap.optJSONArray("layers");
                                if (cellWrap.has("lockScore")) tmpCells[cid].lockScore = cellWrap.optInt("lockScore", tmpCells[cid].lockScore);
                                if (cellWrap.has("lockCardScore")) tmpCells[cid].lockCardScore = cellWrap.optInt("lockCardScore", tmpCells[cid].lockCardScore);
                            }
                        }
                        tmpCells[cid].layers.clear();
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject lo = arr.optJSONObject(i);
                                if (lo != null) {
                                    tmpCells[cid].layers.add(new SolverEngine.Layer(lo.getInt("colour"), lo.getInt("count")));
                                }
                            }
                        }
                        tmpCells[cid].normalize();
                    }
                }
            }

            Map<Integer, List<SolverEngine.Layer>> reqWaits = new HashMap<>();
            JSONObject waitsObj = obj.optJSONObject("waits");
            for (int sid = 1; sid <= 3; sid++) {
                List<SolverEngine.Layer> list = new ArrayList<>();
                if (waitsObj != null) {
                    JSONArray arr = waitsObj.optJSONArray(String.valueOf(sid));
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject lo = arr.optJSONObject(i);
                            if (lo != null) {
                                list.add(new SolverEngine.Layer(lo.getInt("colour"), lo.getInt("count")));
                            }
                        }
                    }
                }
                reqWaits.put(sid, list);
            }

            boolean isFresh = obj.optBoolean("isFreshStageScan", false);
            return SolverEngine.solvePlansToJson(tmpCells, reqWaits, reqScore, stg.targetScore, reqMode, topK, stgNo, isFresh);
        } catch (Exception e) {
            return "{\"plans\":[],\"error\":\"" + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    /** Шанс пройти этап, % (считается только по «⏩ Шаг+Рука», без подсказок); -1 = ещё не считали. */
    public int lastPassProbPct = -1;
    /** Текст прогноза следующей руки (все режимы расчёта). */
    public String lastPredHandText = "";

    public synchronized JSONObject buildWebSyncPayload() {
        JSONObject payload = new JSONObject();
        try {
            payload.put("stateSeq", stateSeq);
            payload.put("snapshot", buildCurrentSnapshotJson());
            payload.put("mode", mode);
            payload.put("passProbPct", lastPassProbPct);
            payload.put("predHandText", lastPredHandText != null ? lastPredHandText : "");
            // Значки прогноза для панели руки: [[{colour,count}...], x3] + результат сверки (N/3, -1 = нет).
            try {
                java.util.List<java.util.List<SolverEngine.Layer>> ph = SolverEngine.getLastNextHandPredicted();
                org.json.JSONArray phArr = new org.json.JSONArray();
                if (ph != null) {
                    for (java.util.List<SolverEngine.Layer> stk : ph) {
                        org.json.JSONArray sj = new org.json.JSONArray();
                        if (stk != null) {
                            for (SolverEngine.Layer lyr : stk) {
                                org.json.JSONObject lj = new org.json.JSONObject();
                                lj.put("colour", lyr.colour);
                                lj.put("count", lyr.count);
                                sj.put(lj);
                            }
                        }
                        phArr.put(sj);
                    }
                }
                payload.put("predHand", phArr);
                payload.put("predCheckN", SolverEngine.getLastHandPredCheck());
            } catch (Exception ignored) {}

            if (pendingDiffResult != null) {
                payload.put("pendingDiff", SolverEngine.boardDiffToJson(pendingDiffResult));
            } else {
                JSONObject noneDiff = new JSONObject();
                noneDiff.put("hasPending", false);
                payload.put("pendingDiff", noneDiff);
            }

            if (lastScreenshotDataUri != null) {
                payload.put("screenshotDataUri", lastScreenshotDataUri);
            }
            if (lastCvAnalysisJson != null) {
                payload.put("cvAnalysis", lastCvAnalysisJson);
            }

            // 1.0.107: число записей текущего файла сессии для бейджа «📜 Лог»
            payload.put("logFileCount", activeLogSeq);
            if (!pendingLogQueue.isEmpty()) {
                JSONArray logArr = new JSONArray();
                for (JSONObject le : pendingLogQueue) {
                    logArr.put(le);
                }
                pendingLogQueue.clear();
                payload.put("logEntries", logArr);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return payload;
    }
}
