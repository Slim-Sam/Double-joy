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
        public final int slotId; // M1.1: позиция руки в окне (1..3) В МОМЕНТ PlaceReq; 0 = не определена
        public final boolean slotFromMap; // G5-6: слот взят из карты handSlotBySeq (а не из индекса окна)

        public PlaceLogEntry(int seq, int cellId, String mergeStr, long tsMs) {
            this(seq, cellId, mergeStr, tsMs, null, 0);
        }

        public PlaceLogEntry(int seq, int cellId, String mergeStr, long tsMs, List<SolverEngine.Layer> layers) {
            this(seq, cellId, mergeStr, tsMs, layers, 0);
        }

        public PlaceLogEntry(int seq, int cellId, String mergeStr, long tsMs, List<SolverEngine.Layer> layers, int slotId) {
            this(seq, cellId, mergeStr, tsMs, layers, slotId, false);
        }

        public PlaceLogEntry(int seq, int cellId, String mergeStr, long tsMs, List<SolverEngine.Layer> layers, int slotId, boolean slotFromMap) {
            this.slotFromMap = slotFromMap;
            this.seq = seq;
            this.cellId = cellId;
            this.mergeStr = mergeStr != null ? mergeStr : "";
            this.tsMs = tsMs;
            this.layers = layers != null ? new ArrayList<>(layers) : new ArrayList<>();
            this.slotId = slotId;
        }
    }

    public static volatile int passId = 0;
    public static volatile int inventoryLoggedPass = 0; // 1.0.88: passId, для которого уже записан инвентарь полей battle
    public static volatile int moveCounter = 0;
    public static volatile int score = 0;
    public static volatile long tsMs = 0;
    public static volatile long updateSeq = 0;
    public static volatile boolean incomplete = true;

    public static volatile Map<Integer, HandEntry> placedHands = new LinkedHashMap<>();
    public static volatile List<HandEntry> window = new ArrayList<>();
    public static volatile List<List<HandEntry>> futureGroups = new ArrayList<>();
    public static final List<PlaceLogEntry> placeLog = new ArrayList<>();
    // F3: исходная позиция руки (seq -> слот 1..3) — запоминается, пока окно полное (3 стопки).
    // Окно сжимается внутри руки ([B,C] — B стоит на слоте 2), поэтому индекс в сжатом окне
    // позицию руки не даёт. Чистится там же, где чистится placeLog.
    private static final Map<Integer, Integer> handSlotBySeq = new java.util.HashMap<>();

    private TrafficState() {}

    public static synchronized void updateBattle(
            int newPassId, int newMoveCounter, int newScore,
            Map<Integer, HandEntry> newPlaced,
            List<HandEntry> newWindow,
            List<List<HandEntry>> newFutureGroups,
            long nowMs
    ) {
        // 1.0.104: рестарт того же этапа без смены passId — в т.ч. когда после рестарта
        // не пришёл move=0, а первым пакетом сразу пришёл ответ на ход 1 (move=1 < 15 или score < oldScore).
        // Старые placedHands и закэшированные в PlaceReq слои прошлой партии нельзя смешивать с новой!
        boolean isRestartSamePass = (newPassId == passId && moveCounter > 0
                && (newMoveCounter < moveCounter
                    || (newScore >= 0 && score >= 0 && newScore < score)));
        if (newPassId > 0 && newPassId != passId) {
            // 1.0.62 (1/4): первичная привязка pass (passId==0) НЕ стирает уже записанные PlaceReq
            // (бой 140032: seq3 записан до первого battle-пакета, затем привязка снесла запись → ложный adopt)
            if (passId != 0) {
                placeLog.clear();
                handSlotBySeq.clear();
            }
            incomplete = (newMoveCounter > 0);
        } else if (isRestartSamePass) {
            PlaceLogEntry pendingFirstMove = null;
            if (newMoveCounter == 1 && !placeLog.isEmpty()) {
                PlaceLogEntry last = placeLog.get(placeLog.size() - 1);
                if (last != null && newPlaced != null && newPlaced.containsKey(last.seq)) {
                    // Сохраняем сам факт хода 1, но сбрасываем layers=null — слои возьмутся только из
                    // свежего newPlaced/placedHands текущей партии, а не из старого кэша.
                    pendingFirstMove = new PlaceLogEntry(last.seq, last.cellId, last.mergeStr, last.tsMs, null, 0, false);
                }
            }
            placeLog.clear();
            if (pendingFirstMove != null) placeLog.add(pendingFirstMove);
            handSlotBySeq.clear();
            incomplete = (newMoveCounter > 0);
        }
        if (newWindow != null && newWindow.size() == 3) {
            // F3: полное трио — фиксируем исходные позиции слотов его рук
            for (int i = 0; i < 3; i++) {
                HandEntry he = newWindow.get(i);
                if (he != null) handSlotBySeq.put(he.seq, i + 1);
            }
        }
        // 1.0.72 (A): placedHands аккумулируется в пределах pass, а не заменяется каждым пакетом
        // (сервер не повторяет старые PlaceReq, их слои должны остаться для replay).
        // 1.0.104: при рестарте того же passId сбрасываем placedHands и заполняем только свежим newPlaced.
        if (newPlaced != null) {
            if (placedHands == null || newPassId != passId || isRestartSamePass) placedHands = new LinkedHashMap<>();
            placedHands.putAll(newPlaced);
        } else if (placedHands == null || newPassId != passId || isRestartSamePass) {
            placedHands = new LinkedHashMap<>();
        }
        passId = newPassId;
        moveCounter = newMoveCounter;
        score = newScore;
        window = newWindow != null ? new ArrayList<>(newWindow) : new ArrayList<>();
        futureGroups = newFutureGroups != null ? new ArrayList<>(newFutureGroups) : new ArrayList<>();
        tsMs = nowMs;
        updateSeq++;
    }

    public static synchronized void recordPlaceReq(int seq, int cellId, String mergeStr, long nowMs) {
        List<SolverEngine.Layer> capturedLayers = null;
        // F3: позиция руки — из карты исходных слотов трио; fallback — индекс в текущем окне
        Integer mappedSlot = handSlotBySeq.get(seq);
        int slotId = (mappedSlot != null) ? mappedSlot : 0;
        if (window != null) {
            for (int i = 0; i < window.size(); i++) {
                HandEntry he = window.get(i);
                if (he == null || he.seq != seq) continue;
                if (slotId == 0) slotId = i + 1;
                if (capturedLayers == null && he.layers != null && !he.layers.isEmpty()) {
                    capturedLayers = new ArrayList<>(he.layers);
                }
                if (slotId > 0 && capturedLayers != null) break;
            }
        }
        if (capturedLayers == null && placedHands != null) {
            HandEntry he = placedHands.get(seq);
            if (he != null && he.layers != null && !he.layers.isEmpty()) {
                capturedLayers = new ArrayList<>(he.layers);
            }
        }
        placeLog.add(new PlaceLogEntry(seq, cellId, mergeStr, nowMs, capturedLayers, slotId, mappedSlot != null));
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
        handSlotBySeq.clear();
        inventoryLoggedPass = 0;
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

    /** M1.1: размер окна руки (0..3) под замком класса. */
    public static synchronized int windowSize() {
        return window != null ? window.size() : 0;
    }

    /**
     * M1.1: снимок ожиданий руки из окна ЛЮБОГО размера под замком класса:
     * slot (индекс записи в окне + 1) -> слои, только записи с непустыми слоями.
     * Окно сжимается внутри руки ([7,8,9] -> [7,9] -> [9]) — ждём столько слотов,
     * сколько реально осталось, вместо протухших экранных трёх.
     */
    public static synchronized Map<Integer, List<SolverEngine.Layer>> snapshotWindowWaits() {
        Map<Integer, List<SolverEngine.Layer>> out = new LinkedHashMap<>();
        if (window != null) {
            for (int i = 0; i < window.size(); i++) {
                HandEntry he = window.get(i);
                if (he != null && he.layers != null && !he.layers.isEmpty()) {
                    // 1.0.66 (п.3): ключ — исходный slotId руки (handSlotBySeq), а не позиция после компрессии окна
                    Integer orig = handSlotBySeq.get(he.seq);
                    out.put(orig != null ? orig : i + 1, new ArrayList<>(he.layers));
                }
            }
        }
        return out;
    }

    public static synchronized void markStopped() {
        tsMs = 0;
        incomplete = true;
    }
}
