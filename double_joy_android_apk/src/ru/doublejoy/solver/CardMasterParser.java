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

    public static void parseBattleMessage(byte[] data, int off, int end, long nowMs) {
        int passId = 0;
        int moveCounter = 0;
        int score = 0;
        Map<Integer, TrafficState.HandEntry> placed = new LinkedHashMap<>();
        List<TrafficState.HandEntry> window = new ArrayList<>();
        List<List<TrafficState.HandEntry>> future = new ArrayList<>();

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
                if (fn == 1) passId = (int) v[0];
                else if (fn == 2) moveCounter = (int) v[0];
                else if (fn == 3) score = (int) v[0];
            } else if (wt == 2) {
                long[] ln = readVarint(data, p, end);
                if (ln == null) break;
                int s = (int) ln[1];
                int e = s + (int) ln[0];
                if (e > end) break;
                if (fn == 9) {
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
                p += 4;
            } else if (wt == 1) {
                p += 8;
            } else {
                break;
            }
        }
        if (passId > 0) {
            TrafficState.updateBattle(passId, moveCounter, score, placed, window, future, nowMs);
        }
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
                int s = (int) ln[1];
                int e = s + (int) ln[0];
                if (e > end) break;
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
                int s = (int) ln[1];
                int e = s + (int) ln[0];
                if (e > end) break;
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
                p = (int) ln[1] + (int) ln[0];
            } else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else break;
        }
        return (colour > 0 && count > 0) ? new SolverEngine.Layer(colour, count) : null;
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
                int s = (int) ln[1];
                int e = s + (int) ln[0];
                if (e > end) break;
                if (fn == 2) mergeStr = new String(data, s, (int) ln[0]);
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
