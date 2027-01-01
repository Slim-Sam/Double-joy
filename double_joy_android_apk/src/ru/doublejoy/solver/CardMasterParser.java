package ru.doublejoy.solver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured CardMaster protobuf parser (read-only) following reference/decode_full.py & decode_bodies.py.
 * Battle message (outer f1):
 *   f1 = passId (1001..1016)
 *   f2 = moveCounter
 *   f3 = score
 *   f9 = placedHands {f1=seq, f2=cellId, f3*=Layer(f1=colour, f2=count)}
 *   f10 = window {f1=seq, f3*=Layer(f1=colour, f2=count)}
 *   f11 = futureGroups {f1*=HandEntry}
 * PlaceReq:
 *   f1=2, f2=mergeStr (optional), f3=cellId, f4=seq
 */
public final class CardMasterParser {
    private CardMasterParser() {}

    private static long[] readVarint(byte[] b, int pos, int end) {
        long val = 0;
        int shift = 0;
        int p = pos;
        while (p < end && shift < 64) {
            int c = b[p++] & 0xFF;
            val |= ((long) (c & 0x7F)) << shift;
            if ((c & 0x80) == 0) return new long[]{val, p};
            shift += 7;
        }
        return null;
    }

    /** 1.0.88: инвентарь полей верхнего уровня последнего разобранного battle-пакета и число f9-записей. */
    private static volatile String lastBattleFields = "";
    private static volatile int lastBattlePlaced = 0;
    private static volatile String pendingInventoryLog = null;

    /** 1.0.88: одна строка инвентаря на passId (забирается диспетчером). */
    public static String takePendingInventoryLog() {
        String s = pendingInventoryLog;
        pendingInventoryLog = null;
        return s;
    }

    public static int lastBattlePlacedCount() {
        return lastBattlePlaced;
    }

    public static void parseBattleMessage(byte[] data, int off, int end, long nowMs) {
        int passId = 0;
        StringBuilder inv = new StringBuilder();
        int placedCount = 0;
        int moveCounter = 0;
        int score = 0;
        Map<Integer, TrafficState.HandEntry> placed = new LinkedHashMap<>();
        List<TrafficState.HandEntry> window = new ArrayList<>();
        List<List<TrafficState.HandEntry>> future = new ArrayList<>();
        boolean complete = true; // аудит: состояние применяется только к целому пакету

        int p = off;
        while (p < end) {
            long[] tag = readVarint(data, p, end);
            if (tag == null) { complete = false; break; }
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 0) {
                long[] v = readVarint(data, p, end);
                if (v == null) { complete = false; break; }
                p = (int) v[1];
                appendField(inv, fn, "v");
                if (fn == 1) passId = (int) v[0];
                else if (fn == 2) moveCounter = (int) v[0];
                else if (fn == 3) score = (int) v[0];
            } else if (wt == 2) {
                long[] ln = readVarint(data, p, end);
                if (ln == null) { complete = false; break; }
                long len = ln[0]; int s = (int) ln[1];
                if (len < 0 || len > (end - s)) { complete = false; break; }
                int e = s + (int) len;
                appendField(inv, fn, "Len=" + len);
                if (fn == 9) {
                    placedCount++;
                    TrafficState.HandEntry he = parseHandEntry(data, s, e, true);
                    if (he != null) placed.put(he.seq, he);
                } else if (fn == 10) {
                    TrafficState.HandEntry he = parseHandEntry(data, s, e, false);
                    if (he != null) window.add(he);
                } else if (fn == 11) {
                    List<TrafficState.HandEntry> grp = parseFutureGroup(data, s, e);
                    if (!grp.isEmpty()) future.add(grp);
                }
                p = e;
            } else if (wt == 5) {
                if (end - p < 4) { complete = false; break; }
                appendField(inv, fn, "I32");
                p += 4;
            } else if (wt == 1) {
                if (end - p < 8) { complete = false; break; }
                appendField(inv, fn, "I64");
                p += 8;
            } else {
                complete = false;
                break;
            }
        }
        lastBattleFields = inv.toString();
        lastBattlePlaced = placedCount;
        if (complete && passId >= 1001 && passId <= 1016) {
            TrafficState.updateBattle(passId, moveCounter, score, placed, window, future, nowMs);
        }
    }

    private static void appendField(StringBuilder inv, int fn, String kind) {
        if (inv.length() > 0) inv.append(',');
        inv.append(fn).append(':').append(kind);
    }

    private static List<TrafficState.HandEntry> parseFutureGroup(byte[] data, int off, int end) {
        List<TrafficState.HandEntry> grp = new ArrayList<>();
        int p = off;
        while (p < end) {
            long[] tag = readVarint(data, p, end);
            if (tag == null) break;
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 2) {
                long[] ln = readVarint(data, p, end);
                if (ln == null) break;
                long len = ln[0]; int s = (int) ln[1];
                if (len < 0 || len > (end - s)) break;
                int e = s + (int) len;
                if (fn == 1) {
                    TrafficState.HandEntry he = parseHandEntry(data, s, e, false);
                    if (he != null) grp.add(he);
                }
                p = e;
            } else if (wt == 0) {
                long[] v = readVarint(data, p, end);
                if (v == null) break;
                p = (int) v[1];
            } else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else break;
        }
        return grp;
    }

    private static TrafficState.HandEntry parseHandEntry(byte[] data, int off, int end, boolean hasCell) {
        int seq = 0;
        int cellId = 0;
        List<SolverEngine.Layer> layers = new ArrayList<>();
        int p = off;
        while (p < end) {
            long[] tag = readVarint(data, p, end);
            if (tag == null) break;
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 0) {
                long[] v = readVarint(data, p, end);
                if (v == null) break;
                p = (int) v[1];
                if (fn == 1) seq = (int) v[0];
                else if (fn == 2 && hasCell) cellId = (int) v[0];
            } else if (wt == 2) {
                long[] ln = readVarint(data, p, end);
                if (ln == null) break;
                long len = ln[0]; int s = (int) ln[1];
                if (len < 0 || len > (end - s)) break;
                int e = s + (int) len;
                if (fn == 3) {
                    SolverEngine.Layer l = parseLayer(data, s, e);
                    if (l != null) layers.add(l);
                }
                p = e;
            } else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else break;
        }
        return seq > 0 ? new TrafficState.HandEntry(seq, cellId, layers) : null;
    }

    private static SolverEngine.Layer parseLayer(byte[] data, int off, int end) {
        int colour = 0;
        int count = 0;
        int p = off;
        while (p < end) {
            long[] tag = readVarint(data, p, end);
            if (tag == null) break;
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 0) {
                long[] v = readVarint(data, p, end);
                if (v == null) break;
                p = (int) v[1];
                if (fn == 1) colour = (int) v[0];
                else if (fn == 2) count = (int) v[0];
            } else if (wt == 2) {
                long[] ln = readVarint(data, p, end);
                if (ln == null) break;
                long len = ln[0]; int s = (int) ln[1];
                if (len < 0 || len > (end - s)) break;
                p = s + (int) len;
            } else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else break;
        }
        return (colour > 0 && count > 0) ? new SolverEngine.Layer(colour, count) : null;
    }

    /** Extract outer field 1 (battle message) from CardMasterViewRespS2C / PlaceRespS2C / InfoRespS2C / Push. */
    public static int[] extractOuterF1(byte[] b, int off, int end) {
        int p = off;
        while (p < end) {
            long[] tag = readVarint(b, p, end);
            if (tag == null) break;
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 2) {
                long[] ln = readVarint(b, p, end);
                if (ln == null) break;
                long len = ln[0]; int s = (int) ln[1];
                if (len < 0 || len > (end - s)) break;
                int e = s + (int) len;
                if (fn == 1) return new int[]{s, e};
                p = e;
            } else if (wt == 0) {
                long[] v = readVarint(b, p, end);
                if (v == null) break;
                p = (int) v[1];
            } else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else break;
        }
        return null;
    }

    /**
     * Single shared dispatch used by both live CaptureOverlayService and FixtureMain.
     * Returns a short log summary line (or null if packet is ignored).
     */
    public static String dispatch(String name, byte[] raw, long nowMs) {
        if (name == null || raw == null || raw.length == 0) return null;
        if (name.contains("PlaceReq")) {
            long prevSeq = TrafficState.updateSeq;
            parsePlaceReq(raw, 0, raw.length, nowMs);
            List<TrafficState.PlaceLogEntry> snap = TrafficState.snapshotPlaceLog();
            if (TrafficState.updateSeq != prevSeq && !snap.isEmpty()) {
                TrafficState.PlaceLogEntry last = snap.get(snap.size() - 1);
                // G5-6: при merge — seq окна руки на момент PlaceReq (PKT)
                StringBuilder winSb = new StringBuilder();
                if (!last.mergeStr.isEmpty() && TrafficState.window != null) {
                    winSb.append(" win=[");
                    for (int wi = 0; wi < TrafficState.window.size(); wi++) {
                        TrafficState.HandEntry whe = TrafficState.window.get(wi);
                        if (wi > 0) winSb.append(",");
                        winSb.append(whe != null ? whe.seq : 0);
                    }
                    winSb.append("]");
                }
                return "PlaceReq seq" + last.seq + "->cell" + last.cellId
                        + (last.mergeStr.isEmpty() ? "" : " merge=" + last.mergeStr) + winSb;
            }
            return null;
        }
        if (name.contains("Move") || name.contains("Hammer") || name.contains("Refresh")) {
            // аудит v2 (б.10г): бустеры/перемещение — без обработки, только лог-диспетчер (имя+размер)
            return "пакет " + name + " len=" + raw.length + " (только лог)";
        }
        if (name.contains("ViewResp") || name.contains("PlaceResp")
                || name.contains("InfoResp") || name.contains("Push")) {
            int[] f1 = extractOuterF1(raw, 0, raw.length);
            if (f1 != null) {
                long prevSeq = TrafficState.updateSeq;
                parseBattleMessage(raw, f1[0], f1[1], nowMs);
                if (TrafficState.updateSeq != prevSeq) {
                    StringBuilder wseq = new StringBuilder();
                    for (int i = 0; i < TrafficState.window.size(); i++) {
                        if (i > 0) wseq.append(",");
                        wseq.append("#").append(TrafficState.window.get(i).seq);
                    }
                    if (TrafficState.passId > 0 && TrafficState.inventoryLoggedPass != TrafficState.passId) {
                        TrafficState.inventoryLoggedPass = TrafficState.passId;
                        pendingInventoryLog = "battle fields pass=" + TrafficState.passId + " msg=" + name
                                + " fields=" + lastBattleFields;
                    }
                    return "battle pass=" + TrafficState.passId
                            + " move=" + TrafficState.moveCounter
                            + " score=" + TrafficState.score
                            + " win=[" + wseq + "]"
                            + " msg=" + name
                            + " placed=" + lastBattlePlaced
                            + " acc=" + (TrafficState.placedHands != null ? TrafficState.placedHands.size() : 0);
                }
            }
        }
        return null;
    }

    public static void parsePlaceReq(byte[] data, int off, int end, long nowMs) {
        int cellId = 0;
        int seq = 0;
        String mergeStr = "";
        int p = off;
        while (p < end) {
            long[] tag = readVarint(data, p, end);
            if (tag == null) break;
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 0) {
                long[] v = readVarint(data, p, end);
                if (v == null) break;
                p = (int) v[1];
                if (fn == 3) cellId = (int) v[0];
                else if (fn == 4) seq = (int) v[0];
            } else if (wt == 2) {
                long[] ln = readVarint(data, p, end);
                if (ln == null) break;
                long len = ln[0]; int s = (int) ln[1];
                if (len < 0 || len > (end - s)) break;
                int e = s + (int) len;
                if (fn == 2) mergeStr = new String(data, s, (int) len);
                p = e;
            } else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else break;
        }
        if (cellId > 0 && seq > 0) {
            TrafficState.recordPlaceReq(seq, cellId, mergeStr, nowMs);
        }
    }
}
