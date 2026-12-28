import ru.doublejoy.solver.CardMasterParser;
import ru.doublejoy.solver.SolverEngine;
import ru.doublejoy.solver.TrafficState;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.List;

/**
 * Fixture verifier for CardMasterParser + TrafficState on cardmaster_fixture_stage1002.txt.
 */
public class FixtureMain {
    static byte[] hexToBytes(String hex) {
        int n = hex.length();
        byte[] out = new byte[n / 2];
        for (int i = 0; i < n; i += 2) {
            out[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return out;
    }

    static long[] readVarint(byte[] b, int pos, int end) {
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

    // Extract outer field 1 (battle message) from CardMasterViewRespS2C / CardMasterPlaceRespS2C
    static int[] extractOuterF1(byte[] b) {
        int p = 0, end = b.length;
        while (p < end) {
            long[] tag = readVarint(b, p, end);
            if (tag == null) break;
            p = (int) tag[1];
            int fn = (int) (tag[0] >>> 3);
            int wt = (int) (tag[0] & 7);
            if (wt == 2) {
                long[] ln = readVarint(b, p, end);
                if (ln == null) break;
                int s = (int) ln[1];
                int e = s + (int) ln[0];
                if (fn == 1 && e <= end) return new int[]{s, e};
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

    static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FIXTURE FAIL: " + msg);
        }
    }

    static String fmtLayers(List<SolverEngine.Layer> ls) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < ls.size(); i++) {
            if (i > 0) sb.append(",");
            SolverEngine.Layer l = ls.get(i);
            sb.append("(").append(l.colour).append(",").append(l.count).append(")");
        }
        return sb.append("]").toString();
    }

    public static void main(String[] args) throws Exception {
        String path = args.length > 0 ? args[0] : "double_joy_android_apk/fixtures/cardmaster_fixture_stage1002.txt";
        int pkts = 0;
        long ts = 1000L;
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (!line.startsWith("PKT ")) continue;
                String[] parts = line.split("\\s+");
                if (parts.length < 4) continue;
                String name = parts[2];
                byte[] raw = hexToBytes(parts[3]);
                pkts++;
                ts += 100L;
                if (name.contains("PlaceReq")) {
                    CardMasterParser.parsePlaceReq(raw, 0, raw.length, ts);
                } else if (name.contains("ViewResp") || name.contains("PlaceResp")) {
                    int[] f1 = extractOuterF1(raw);
                    if (f1 != null) {
                        CardMasterParser.parseBattleMessage(raw, f1[0], f1[1], ts);
                    }
                }
            }
        }

        System.out.println("=== FixtureMain: " + path + " (pkts=" + pkts + ") ===");
        System.out.println("passId=" + TrafficState.passId + " moveCounter=" + TrafficState.moveCounter + " score=" + TrafficState.score);
        System.out.print("placedHands:");
        for (TrafficState.HandEntry he : TrafficState.placedHands.values()) {
            System.out.print(" #" + he.seq + "->cell" + he.cellId + fmtLayers(he.layers));
        }
        System.out.println();
        System.out.print("window:");
        for (TrafficState.HandEntry he : TrafficState.window) {
            System.out.print(" #" + he.seq + fmtLayers(he.layers));
        }
        System.out.println();
        System.out.println("futureGroups.size=" + TrafficState.futureGroups.size());
        System.out.print("placeLog:");
        for (TrafficState.PlaceLogEntry pl : TrafficState.placeLog) {
            System.out.print(" [seq" + pl.seq + "->cell" + pl.cellId + " merge=\"" + pl.mergeStr + "\"]");
        }
        System.out.println();

        check(TrafficState.passId == 1002, "expected passId=1002, got " + TrafficState.passId);
        check(TrafficState.moveCounter == 9, "expected moveCounter=9, got " + TrafficState.moveCounter);
        check(TrafficState.score == 22, "expected score=22, got " + TrafficState.score);
        check(TrafficState.placedHands.containsKey(5) && TrafficState.placedHands.get(5).cellId == 2, "missing #5->cell2");
        check(TrafficState.placedHands.containsKey(9) && TrafficState.placedHands.get(9).cellId == 15, "missing #9->cell15");
        check(TrafficState.placedHands.containsKey(7) && TrafficState.placedHands.get(7).cellId == 19, "missing #7->cell19");
        check(TrafficState.placedHands.containsKey(8) && TrafficState.placedHands.get(8).cellId == 31, "missing #8->cell31");
        check(TrafficState.window.size() == 3, "expected window size=3, got " + TrafficState.window.size());
        check(TrafficState.window.get(0).seq == 10 && TrafficState.window.get(1).seq == 11 && TrafficState.window.get(2).seq == 12, "window seq mismatch");
        check(TrafficState.futureGroups.size() == 2, "expected futureGroups=2, got " + TrafficState.futureGroups.size());
        boolean hasSeq8Merge = false;
        for (TrafficState.PlaceLogEntry pl : TrafficState.placeLog) {
            if (pl.seq == 8 && pl.cellId == 31 && "32_31".equals(pl.mergeStr)) hasSeq8Merge = true;
        }
        check(hasSeq8Merge, "missing placeLog seq8->cell31 mergeStr=\"32_31\"");

        System.out.println("FIXTURE_PASS=1");
    }
}
