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
        int placeRespCount = 0; // M1.1: ассерты сжатия окна после каждого PlaceResp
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
                CardMasterParser.dispatch(name, raw, ts);
                if ("CardMasterPlaceRespS2C".equals(name)) {
                    placeRespCount++;
                    java.util.Map<Integer, List<SolverEngine.Layer>> ww = TrafficState.snapshotWindowWaits();
                    java.util.List<Integer> wseqs = new java.util.ArrayList<>();
                    for (TrafficState.HandEntry he : TrafficState.window) wseqs.add(he != null ? he.seq : -1);
                    if (placeRespCount == 1) {
                        // seq8 положен: окно сжалось [7,8,9] -> [7,9]
                        check(ww.size() == 2, "M1.1 after seq8 PlaceResp: window waits=" + ww.size() + ", want 2");
                        check(wseqs.equals(java.util.List.of(7, 9)), "M1.1 after seq8: window seqs=" + wseqs + ", want [7, 9]");
                        check(ww.containsKey(1) && ww.containsKey(2), "M1.1 after seq8: slots 1..2 must hold layers");
                    } else if (placeRespCount == 2) {
                        // seq7 положен: окно сжалось [7,9] -> [9]
                        check(ww.size() == 1, "M1.1 after seq7 PlaceResp: window waits=" + ww.size() + ", want 1");
                        check(wseqs.equals(java.util.List.of(9)), "M1.1 after seq7: window seqs=" + wseqs + ", want [9]");
                        check(ww.containsKey(1), "M1.1 after seq7: slot 1 must hold layers");
                    } else if (placeRespCount == 3) {
                        // seq9 положен: пришла НОВАЯ рука [10,11,12]
                        check(ww.size() == 3, "M1.1 after seq9 PlaceResp: window waits=" + ww.size() + ", want 3");
                        check(wseqs.equals(java.util.List.of(10, 11, 12)), "M1.1 after seq9: window seqs=" + wseqs + ", want [10, 11, 12]");
                    }
                    System.out.println("WINDOW_WAITS after PlaceResp#" + placeRespCount
                            + ": slots=" + ww.size() + " seqs=" + wseqs);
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
        for (TrafficState.PlaceLogEntry pl : TrafficState.snapshotPlaceLog()) {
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
        for (TrafficState.PlaceLogEntry pl : TrafficState.snapshotPlaceLog()) {
            if (pl.seq == 8 && pl.cellId == 31 && "32_31".equals(pl.mergeStr)) hasSeq8Merge = true;
        }
        check(hasSeq8Merge, "missing placeLog seq8->cell31 mergeStr=\"32_31\"");

        // Аудит v2.1 (Ф1): replay placeLog через SolverEngine.applyMergePairs на синтетической доске.
        // Стопки доски, на которые ссылается слияние, но чьи PlaceReq вне отрывка, досыпаются из
        // placedHands (ниже); кладки берутся как в buildBoardFromTraffic: entry.layers, иначе
        // placedHands[seq], иначе окно по seq. Проверяется МЕХАНИКА пар (перелив from==cellId,
        // долив to==cellId, нормализация), а не содержимое реальной доски этапа.
        SolverEngine.CellState[] mboard = new SolverEngine.CellState[SolverEngine.MAX_POS_COUNT + 1];
        // кладки, чьи PlaceReq вне отрывка фикстуры (напр. #5->cell2), досыпаем из placedHands —
        // их клетки могут быть целями/источниками слияний внутри отрывка
        java.util.Set<Integer> inLog = new java.util.HashSet<>();
        for (TrafficState.PlaceLogEntry pl0 : TrafficState.snapshotPlaceLog()) inLog.add(pl0.seq);
        for (TrafficState.HandEntry he0 : TrafficState.placedHands.values()) {
            if (he0 == null || inLog.contains(he0.seq)) continue;
            if (he0.layers != null && !he0.layers.isEmpty() && he0.cellId >= 1 && he0.cellId <= SolverEngine.MAX_POS_COUNT) {
                if (mboard[he0.cellId] == null) mboard[he0.cellId] = new SolverEngine.CellState(he0.cellId, 1);
                for (SolverEngine.Layer l0 : he0.layers) mboard[he0.cellId].layers.add(l0.copy());
            }
        }
        // источник слияния seq8 — стопка клетки 32, лежавшая на доске ДО отрывка (hand #4->cell32
        // виден только в транзиентном ViewResp и в финальный placedHands не попадает): синтетическая
        // замена содержимого, чтобы пара 32_31 физически могла перелиться
        if (mboard[32] == null) {
            SolverEngine.CellState seed32 = new SolverEngine.CellState(32, 1);
            seed32.layers.add(new SolverEngine.Layer(1, 1));
            mboard[32] = seed32;
        }
        int mergeApplied = 0;
        int mergeTotal = 0;
        boolean seq8Applied = false;
        boolean seq10Applied = false;
        for (TrafficState.PlaceLogEntry pl : TrafficState.snapshotPlaceLog()) {
            SolverEngine.CellState[] work = new SolverEngine.CellState[SolverEngine.MAX_POS_COUNT + 1];
            for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                if (mboard[cid] != null) work[cid] = mboard[cid].copy();
            }
            List<SolverEngine.Layer> lay = (pl.layers != null && !pl.layers.isEmpty()) ? pl.layers : null;
            if (lay == null) {
                TrafficState.HandEntry he = TrafficState.placedHands.get(pl.seq);
                if (he != null && he.layers != null && !he.layers.isEmpty()) lay = he.layers;
            }
            if (lay == null) {
                for (TrafficState.HandEntry he : TrafficState.window) {
                    if (he != null && he.seq == pl.seq && he.layers != null && !he.layers.isEmpty()) { lay = he.layers; break; }
                }
            }
            if (lay != null) {
                if (work[pl.cellId] == null) work[pl.cellId] = new SolverEngine.CellState(pl.cellId, 1);
                for (SolverEngine.Layer l : lay) work[pl.cellId].layers.add(l.copy());
            }
            if (pl.mergeStr != null && !pl.mergeStr.isEmpty()) {
                java.util.List<SolverEngine.MergePairResult> mrs = SolverEngine.applyMergePairs(work, pl.mergeStr);
                boolean all = !mrs.isEmpty();
                for (SolverEngine.MergePairResult mp : mrs) {
                    mergeTotal++;
                    if (mp.applied) {
                        mergeApplied++;
                        System.out.println("MERGE seq" + pl.seq + " " + mp.from + "_" + mp.to + ": applied");
                    } else {
                        all = false;
                        System.out.println("MERGE seq" + pl.seq + " " + mp.from + "_" + mp.to + ": NOT APPLIED (" + mp.reason + ")");
                    }
                }
                if (all) {
                    if (pl.seq == 8) seq8Applied = true;
                    if (pl.seq == 10) seq10Applied = true;
                    for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) mboard[cid] = work[cid];
                }
            } else {
                for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) mboard[cid] = work[cid];
            }
        }
        System.out.println("MERGE_SUMMARY: applied=" + mergeApplied + "/" + mergeTotal
                + " seq8_32_31=" + (seq8Applied ? "applied" : "NOT")
                + " seq10_10_2=" + (seq10Applied ? "applied" : "NOT"));
        check(mergeTotal > 0 && mergeApplied == mergeTotal, "merge pairs not applied: " + mergeApplied + "/" + mergeTotal);
        check(seq8Applied, "merge seq8 32_31 not applied");
        check(seq10Applied, "merge seq10 10_2 not applied");

        // === M1: гейты TrafficState.windowSignature (solve только на новую руку) ===
        java.util.List<TrafficState.HandEntry> sigOrigWindow = new java.util.ArrayList<>(TrafficState.window);
        String sigBase = TrafficState.windowSignature();
        check("1002:10,11,12".equals(sigBase), "window signature base format mismatch: \"" + sigBase + "\"");
        check(sigBase.equals(TrafficState.windowSignature()), "same window seqs must give same signature");
        // сдвиг окна (как после укладки руки): ушли #10, пришла синтетическая #13
        java.util.List<TrafficState.HandEntry> sigShifted = new java.util.ArrayList<>(sigOrigWindow);
        sigShifted.remove(0);
        sigShifted.add(new TrafficState.HandEntry(13, 0, null));
        TrafficState.updateBattle(TrafficState.passId, TrafficState.moveCounter, TrafficState.score,
                TrafficState.placedHands, sigShifted, TrafficState.futureGroups, TrafficState.tsMs + 1);
        String sigShift = TrafficState.windowSignature();
        check("1002:11,12,13".equals(sigShift) && !sigShift.equals(sigBase),
                "shifted window must give different signature: \"" + sigShift + "\"");
        // пустое окно — сигнатура без seq
        TrafficState.updateBattle(TrafficState.passId, TrafficState.moveCounter, TrafficState.score,
                TrafficState.placedHands, new java.util.ArrayList<>(), TrafficState.futureGroups, TrafficState.tsMs + 2);
        String sigEmpty = TrafficState.windowSignature();
        check((TrafficState.passId + ":").equals(sigEmpty),
                "empty window signature must have no seqs: \"" + sigEmpty + "\"");
        check(!sigEmpty.equals(sigBase) && !sigEmpty.equals(sigShift), "empty signature must differ from non-empty");
        // восстановление окна с теми же seq (новые HandEntry) — сигнатура совпадает с исходной
        TrafficState.updateBattle(TrafficState.passId, TrafficState.moveCounter, TrafficState.score,
                TrafficState.placedHands, sigOrigWindow, TrafficState.futureGroups, TrafficState.tsMs + 3);
        check(sigBase.equals(TrafficState.windowSignature()),
                "restored window must reproduce base signature");
        System.out.println("WINDOW_SIG: base=\"" + sigBase + "\" shifted=\"" + sigShift
                + "\" empty=\"" + sigEmpty + "\" -> OK");

        // === M1.1 (б) + F1/F3: юнит step-down на сфабрикованном плане (слоты 1,2,3 — разные слои) ===
        SolverEngine.SolvePlan sdPlan = new SolverEngine.SolvePlan();
        sdPlan.steps = new java.util.ArrayList<>();
        int[] sdSlots = {1, 2, 3};
        int[] sdCells = {5, 8, 12};
        int[][] sdLayers = {{1, 1}, {2, 2}, {3, 3}};
        for (int i = 0; i < 3; i++) {
            SolverEngine.StepMove sm = new SolverEngine.StepMove();
            sm.stepNum = sdSlots[i];
            sm.slotId = sdSlots[i];
            sm.targetCellId = sdCells[i];
            sm.cardLayers = new java.util.ArrayList<>();
            sm.cardLayers.add(new SolverEngine.Layer(sdLayers[i][0], sdLayers[i][1]));
            sdPlan.steps.add(sm);
        }
        check(SolverEngine.applyPlacedStepDown(sdPlan, 2, null), "step-down by slotId=2 failed");
        check(sdPlan.steps.size() == 2, "step-down: plan size=" + sdPlan.steps.size() + ", want 2");
        // F1: stepNum НЕ перенумеровываются — остались исходные номера слотов
        check(sdPlan.steps.get(0).slotId == 1 && sdPlan.steps.get(0).stepNum == 1,
                "step-down: first step must stay slot1 stepNum1 (no renumber)");
        check(sdPlan.steps.get(1).slotId == 3 && sdPlan.steps.get(1).stepNum == 3,
                "step-down: second step must stay slot3 stepNum3 (no renumber)");
        java.util.List<SolverEngine.Layer> sdMatch = new java.util.ArrayList<>();
        sdMatch.add(new SolverEngine.Layer(1, 1));
        // F3(б): slotId не найден (0) -> fallback по точным слоям
        check(SolverEngine.applyPlacedStepDown(sdPlan, 0, sdMatch), "step-down by exact layers (1,1) failed");
        check(sdPlan.steps.size() == 1 && sdPlan.steps.get(0).slotId == 3 && sdPlan.steps.get(0).stepNum == 3,
                "step-down by layers: remaining step must be slot3 stepNum3");
        check(!SolverEngine.applyPlacedStepDown(sdPlan, 2, null), "step-down of absent slot must return false");
        // F3(б): slotId задан, но такого шага нет -> fallback по слоям (не else-if)
        java.util.List<SolverEngine.Layer> sdMatch3 = new java.util.ArrayList<>();
        sdMatch3.add(new SolverEngine.Layer(3, 3));
        check(SolverEngine.applyPlacedStepDown(sdPlan, 2, sdMatch3), "step-down: slotId miss must fall back to layers");
        check(sdPlan.steps.isEmpty(), "step-down: plan must be empty after layer fallback");
        System.out.println("STEPDOWN: slot2 removed -> slots [1,3] stepNum [1,3] kept; by-layers (1,1) -> [slot3 stepNum3]; slotId miss -> layers OK; absent=false -> OK");

        // === F3(а)+(б): сжатие руки [7,8,9] -> [7,9] -> [9] -> [] — слоты 2,1,3 снимаются по карте исходных слотов ===
        TrafficState.reset();
        java.util.List<TrafficState.HandEntry> hT = new java.util.ArrayList<>();
        hT.add(new TrafficState.HandEntry(7, 0, java.util.Arrays.asList(new SolverEngine.Layer(1, 1))));
        hT.add(new TrafficState.HandEntry(8, 0, java.util.Arrays.asList(new SolverEngine.Layer(2, 2))));
        hT.add(new TrafficState.HandEntry(9, 0, java.util.Arrays.asList(new SolverEngine.Layer(3, 3))));
        TrafficState.updateBattle(1002, 0, 0, null, hT, null, 1L);
        java.util.List<TrafficState.HandEntry> w1 = new java.util.ArrayList<>();
        w1.add(hT.get(0)); w1.add(hT.get(2));
        TrafficState.updateBattle(1002, 1, 0, null, w1, null, 2L);
        TrafficState.recordPlaceReq(8, 10, null, 3L);            // seq8 — исходный слот 2 (окно уже [7,9])
        java.util.List<TrafficState.HandEntry> w2 = new java.util.ArrayList<>();
        w2.add(hT.get(2));
        TrafficState.updateBattle(1002, 2, 0, null, w2, null, 4L);
        TrafficState.recordPlaceReq(7, 11, null, 5L);            // seq7 — исходный слот 1 (окно [9])
        TrafficState.updateBattle(1002, 3, 0, null, new java.util.ArrayList<>(), null, 6L);
        TrafficState.recordPlaceReq(9, 12, null, 7L);            // seq9 — исходный слот 3 (окно пусто)
        java.util.List<TrafficState.PlaceLogEntry> pl = TrafficState.snapshotPlaceLog();
        check(pl.size() == 3 && pl.get(0).slotId == 2 && pl.get(1).slotId == 1 && pl.get(2).slotId == 3,
                "F3: slotId by seq must be 8->2, 7->1, 9->3 (got "
                        + (pl.size() > 0 ? pl.get(0).slotId : -1) + "," + (pl.size() > 1 ? pl.get(1).slotId : -1) + ","
                        + (pl.size() > 2 ? pl.get(2).slotId : -1) + ")");
        SolverEngine.SolvePlan cPlan = new SolverEngine.SolvePlan();
        cPlan.steps = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            SolverEngine.StepMove sm = new SolverEngine.StepMove();
            sm.stepNum = i + 1; sm.slotId = i + 1; sm.targetCellId = 5 + i;
            sm.cardLayers = new java.util.ArrayList<>();
            sm.cardLayers.add(new SolverEngine.Layer(i + 1, i + 1));
            cPlan.steps.add(sm);
        }
        check(SolverEngine.applyPlacedStepDown(cPlan, pl.get(0).slotId, pl.get(0).layers), "F3: seq8 step-down failed");
        check(cPlan.steps.size() == 2 && cPlan.steps.get(1).slotId == 3 && cPlan.steps.get(1).stepNum == 3,
                "F3: after seq8 step-down slots must be [1,3] stepNum [1,3]");
        check(SolverEngine.applyPlacedStepDown(cPlan, pl.get(1).slotId, pl.get(1).layers), "F3: seq7 step-down failed");
        check(cPlan.steps.size() == 1 && cPlan.steps.get(0).slotId == 3 && cPlan.steps.get(0).stepNum == 3,
                "F3: after seq7 step-down only slot3 stepNum3 must remain");
        check(SolverEngine.applyPlacedStepDown(cPlan, pl.get(2).slotId, pl.get(2).layers), "F3: seq9 step-down failed");
        check(cPlan.steps.isEmpty(), "F3: plan must be empty after all 3 step-downs");
        System.out.println("STEPDOWN_COMPRESSED: window [7,8,9]->[7,9]->[9]->[] slots by map 2,1,3 -> plan emptied, stepNum kept -> OK");

        // === F10: слияние вижн-среза в клетку, известную серверу ===
        java.util.List<SolverEngine.Layer> srvA = new java.util.ArrayList<>();
        srvA.add(new SolverEngine.Layer(1, 3)); srvA.add(new SolverEngine.Layer(4, 1));
        java.util.List<SolverEngine.Layer> visEmpty = new java.util.ArrayList<>();
        java.util.List<SolverEngine.Layer> mA = SolverEngine.mergeVisionIntoServerCell(srvA, visEmpty);
        check(mA.size() == 2 && mA.get(0).colour == 1 && mA.get(0).count == 3 && mA.get(1).colour == 4,
                "F10: vision empty + server occupied must keep server layers");
        java.util.List<SolverEngine.Layer> srvEmpty = new java.util.ArrayList<>();
        java.util.List<SolverEngine.Layer> visOne = new java.util.ArrayList<>();
        visOne.add(new SolverEngine.Layer(2, 8));
        java.util.List<SolverEngine.Layer> mB = SolverEngine.mergeVisionIntoServerCell(srvEmpty, visOne);
        check(mB.size() == 1 && mB.get(0).colour == 2 && mB.get(0).count == 8,
                "F10: server empty + vision occupied must take vision layers");
        java.util.List<SolverEngine.Layer> visTop = new java.util.ArrayList<>();
        visTop.add(new SolverEngine.Layer(1, 3)); visTop.add(new SolverEngine.Layer(5, 1));
        java.util.List<SolverEngine.Layer> mC = SolverEngine.mergeVisionIntoServerCell(srvA, visTop);
        check(mC.size() == 2 && mC.get(0).colour == 1 && mC.get(0).count == 3 && mC.get(1).colour == 5 && mC.get(1).count == 1,
                "F10: both occupied must keep server layers and take only vision top colour");
        // покрытие серверу: клетка кладки, обе стороны слияния, клетка руки
        TrafficState.reset();
        TrafficState.recordPlaceReq(40, 10, "10_2", 1L);
        java.util.Set<Integer> cov = SolverEngine.serverCoveredCells();
        check(cov.contains(10) && cov.contains(2) && !cov.contains(11),
                "F10: server coverage must include place cell and both merge cells, not unrelated cells");
        System.out.println("F10_MERGE: vision-empty keeps server layers; server-empty takes vision; both -> top colour only; coverage {10,2} -> OK");

        System.out.println("FIXTURE_PASS=1");
    }
}
