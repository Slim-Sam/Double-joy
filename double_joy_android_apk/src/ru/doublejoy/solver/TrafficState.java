package ru.doublejoy.solver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Traffic state holder populated by CardMasterParser from GateDecoder callbacks.
 * Read by CaptureOverlayService (board replay via placeLog, hand window, future queue).
 * All writers are synchronized; external reads of placeLog go through snapshotPlaceLog().
 */
public final class TrafficState {
    public static final class HandEntry {
        public final int seq;
        public final int cellId; // 0 for window/future hands
        public final List<SolverEngine.Layer> layers;

        public HandEntry(int seq, int cellId, List<SolverEngine.Layer> layers) {
            this.seq = seq;
            this.cellId = cellId;
            this.layers = layers != null ? layers : new ArrayList<>();
        }
    }

    public static final class PlaceLogEntry {
        public final int seq;
        public final int cellId;
        public final String mergeStr;
        public final long tsMs;
        public final List<SolverEngine.Layer> layers;

        public PlaceLogEntry(int seq, int cellId, String mergeStr, long tsMs) {
            this(seq, cellId, mergeStr, tsMs, null);
        }

        public PlaceLogEntry(int seq, int cellId, String mergeStr, long tsMs, List<SolverEngine.Layer> layers) {
            this.seq = seq;
            this.cellId = cellId;
            this.mergeStr = mergeStr != null ? mergeStr : "";
            this.tsMs = tsMs;
            this.layers = layers != null ? new ArrayList<>(layers) : new ArrayList<>();
        }
    }

    public static volatile int passId = 0;
    public static volatile int moveCounter = 0;
    public static volatile int score = 0;
    public static volatile long tsMs = 0;
    public static volatile long updateSeq = 0;
    public static volatile boolean incomplete = true;

    public static volatile Map<Integer, HandEntry> placedHands = new LinkedHashMap<>();
    public static volatile List<HandEntry> window = new ArrayList<>();
    public static volatile List<List<HandEntry>> futureGroups = new ArrayList<>();
    public static final List<PlaceLogEntry> placeLog = new ArrayList<>();

    private TrafficState() {}

    public static synchronized void updateBattle(
            int newPassId, int newMoveCounter, int newScore,
            Map<Integer, HandEntry> newPlaced,
            List<HandEntry> newWindow,
            List<List<HandEntry>> newFutureGroups,
            long nowMs
    ) {
        if (newPassId > 0 && newPassId != passId) {
            placeLog.clear();
            incomplete = (newMoveCounter > 0);
        } else if (newPassId == passId && newMoveCounter == 0 && moveCounter > 0) {
            // аудит: рестарт того же этапа (moveCounter сброшен на 0) — placeLog тоже чистим
            placeLog.clear();
            incomplete = (newMoveCounter > 0);
        }
        passId = newPassId;
        moveCounter = newMoveCounter;
        score = newScore;
        placedHands = newPlaced != null ? new LinkedHashMap<>(newPlaced) : new LinkedHashMap<>();
        window = newWindow != null ? new ArrayList<>(newWindow) : new ArrayList<>();
        futureGroups = newFutureGroups != null ? new ArrayList<>(newFutureGroups) : new ArrayList<>();
        tsMs = nowMs;
        updateSeq++;
    }

    public static synchronized void recordPlaceReq(int seq, int cellId, String mergeStr, long nowMs) {
        List<SolverEngine.Layer> capturedLayers = null;
        if (window != null) {
            for (HandEntry he : window) {
                if (he != null && he.seq == seq && he.layers != null && !he.layers.isEmpty()) {
                    capturedLayers = new ArrayList<>(he.layers);
                    break;
                }
            }
        }
        if (capturedLayers == null && placedHands != null) {
            HandEntry he = placedHands.get(seq);
            if (he != null && he.layers != null && !he.layers.isEmpty()) {
                capturedLayers = new ArrayList<>(he.layers);
            }
        }
        placeLog.add(new PlaceLogEntry(seq, cellId, mergeStr, nowMs, capturedLayers));
        tsMs = nowMs;
        updateSeq++;
    }

    public static synchronized void updatePlaceRespScore(int newScore, long nowMs) {
        if (newScore >= 0) score = newScore;
        tsMs = nowMs;
        updateSeq++;
    }

    /** Аудит 0.5-2: единственный способ чтения placeLog извне — снимок под замком TrafficState.class (PlaceLogEntry иммутабелен, мелкой копии достаточно). */
    public static synchronized List<PlaceLogEntry> snapshotPlaceLog() {
        return new ArrayList<>(placeLog);
    }

    public static synchronized void reset() {
        passId = 0;
        moveCounter = 0;
        score = 0;
        tsMs = 0;
        updateSeq = 0;
        incomplete = true;
        placedHands = new LinkedHashMap<>();
        window = new ArrayList<>();
        futureGroups = new ArrayList<>();
        placeLog.clear();
    }

    /** M1: сигнатура окна руки (passId + seq'и окна, напр. "1003:4,5,6") под замком класса; пустое окно — без seq ("1003:"). */
    public static synchronized String windowSignature() {
        StringBuilder sb = new StringBuilder().append(passId).append(':');
        if (window != null) {
            boolean first = true;
            for (HandEntry he : window) {
                if (he == null) continue;
                if (!first) sb.append(',');
                sb.append(he.seq);
                first = false;
            }
        }
        return sb.toString();
    }

    public static synchronized void markStopped() {
        tsMs = 0;
        incomplete = true;
    }
}
