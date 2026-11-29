package ru.doublejoy.solver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Headless-планировщик ходов «Двойная радость»: состояние уровня → точный план.
 *
 * Запуск:
 *   javac -cp android.jar:tools/lib/json.jar -sourcepath double_joy_android_apk/src:tools \
 *         -d /tmp/djsolver tools/PlanSolver.java
 *   java -cp /tmp/djsolver:android.jar:tools/lib/json.jar ru.doublejoy.solver.PlanSolver state.json
 *
 * Формат state.json:
 * {
 *   "stage": 12,            // номер этапа (для targetScore/советов); можно опустить, если есть "target"
 *   "score": 150,           // текущие очки
 *   "target": 600,          // целевой счёт (если нет stage)
 *   "mode": "deep",         // fast | survival | deep | optimal (по умолчанию deep)
 *   "cells":  { "5": [[4,5],[2,3]], "6": [[6,6]] },   // cellId -> слои [colour,count] (сверху вниз)
 *   "waits":  { "1": [[5,6]], "2": [[2,5]], "3": [[7,6],[3,2]] }  // слоты руки 1..3
 * }
 *
 * Печатает пошаговый план: Слот #N (содержимое) → Клетка #M, счёт после, прогноз.
 */
public final class PlanSolver {

    static Map<Integer, SolverEngine.StageCfg> loadStages(String path) throws Exception {
        Map<Integer, SolverEngine.StageCfg> out = new HashMap<>();
        String txt = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
        JSONObject root = new JSONObject(txt);
        JSONArray arr = root.getJSONArray("stages");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject sj = arr.getJSONObject(i);
            SolverEngine.StageCfg sc = new SolverEngine.StageCfg();
            sc.stageNo = sj.getInt("stageNo");
            sc.targetScore = sj.getInt("targetScore");
            sc.boardType = sj.optInt("boardType", 1);
            JSONArray cj = sj.getJSONArray("cells");
            for (int k = 0; k < cj.length(); k++) {
                JSONObject c = cj.getJSONObject(k);
                SolverEngine.StageCellCfg scc = new SolverEngine.StageCellCfg();
                scc.cellId = c.getInt("cellId");
                scc.unlockCellScore = c.optInt("unlockCellScore", 0);
                scc.unlockCardScore = c.optInt("unlockCardScore", 0);
                JSONArray initArr = c.optJSONArray("initLayers");
                if (initArr != null) {
                    for (int m = 0; m < initArr.length(); m++) {
                        JSONObject lj = initArr.getJSONObject(m);
                        scc.initLayers.add(new SolverEngine.Layer(lj.getInt("colour"), lj.getInt("count")));
                    }
                }
                sc.cells.add(scc);
            }
            out.put(sc.stageNo, sc);
        }
        return out;
    }

    static List<SolverEngine.Layer> parseLayers(JSONArray arr) throws Exception {
        List<SolverEngine.Layer> ls = new ArrayList<>();
        if (arr == null) return ls;
        for (int i = 0; i < arr.length(); i++) {
            JSONArray p = arr.getJSONArray(i);
            ls.add(new SolverEngine.Layer(p.getInt(0), p.getInt(1)));
        }
        return ls;
    }

    static String layersText(List<SolverEngine.Layer> ls) {
        if (ls == null || ls.isEmpty()) return "—";
        StringBuilder sb = new StringBuilder();
        for (SolverEngine.Layer l : ls) {
            if (sb.length() > 0) sb.append("+");
            sb.append(SolverEngine.SHORT_NAMES_RU[l.colour]).append("×").append(l.count);
        }
        return sb.toString();
    }

    /** Координаты клетки для человека: колонка (1..6 сверху вниз по игре) и позиция в колонке (1..7). */
    static String cellHuman(int cellId) {
        int col = (cellId + 6) / 7;          // ceil(cellId/7) — колонка 1..6
        int pos = ((cellId - 1) % 7) + 1;    // позиция 1..7 внутри колонки
        return "колонка " + col + ", ячейка " + pos;
    }

    public static void main(String[] args) throws Exception {
        boolean jsonMode = false;
        String statePath = null;
        String stagesPath = null;
        for (String a : args) {
            if ("--json".equals(a)) jsonMode = true;
            else if (statePath == null) statePath = a;
            else stagesPath = a;
        }
        if (statePath == null) {
            System.err.println("usage: PlanSolver state.json [stages_config.json] [--json]");
            System.exit(2);
        }
        JSONObject st = new JSONObject(new String(Files.readAllBytes(Paths.get(statePath)), StandardCharsets.UTF_8));

        int stageNo = st.optInt("stage", -1);
        int score = st.optInt("score", 0);
        int target = st.optInt("target", -1);
        String mode = st.optString("mode", "deep");
        if (stagesPath == null) stagesPath = "double_joy_android_apk/assets/stages_config.json";

        Map<Integer, SolverEngine.StageCfg> stages = loadStages(stagesPath);
        SolverEngine.StageCfg sc = stageNo > 0 ? stages.get(stageNo) : null;
        if (target < 0) {
            if (sc != null) target = sc.targetScore;
            else throw new IllegalArgumentException("нет target: укажи \"target\" или \"stage\"");
        }

        // --- поле ---
        SolverEngine.CellState[] board = new SolverEngine.CellState[SolverEngine.MAX_POS_COUNT + 1];
        for (int i = 1; i <= SolverEngine.MAX_POS_COUNT; i++) board[i] = new SolverEngine.CellState(i, 0);
        JSONObject cells = st.getJSONObject("cells");
        java.util.Iterator<String> it = cells.keys();
        while (it.hasNext()) {
            String key = it.next();
            int cid = Integer.parseInt(key);
            SolverEngine.CellState cs = new SolverEngine.CellState(cid, 1);
            cs.layers.addAll(parseLayers(cells.getJSONArray(key)));
            cs.normalize();
            board[cid] = cs;
        }
        // если этап задан: все клетки его конфига существуют (exist=1);
        // JSON-поле накладывается поверх (занятые стопками), остальные — пустые
        if (sc != null) {
            for (SolverEngine.StageCellCfg scc : sc.cells) {
                SolverEngine.CellState cs = board[scc.cellId];
                if (cs.exist == 0) {
                    cs = new SolverEngine.CellState(scc.cellId, 1);
                    board[scc.cellId] = cs;
                }
                if (scc.unlockCellScore > score) cs.lockScore = scc.unlockCellScore;
                if (scc.unlockCardScore > score) cs.lockCardScore = scc.unlockCardScore;
            }
        }

        // --- рука ---
        Map<Integer, List<SolverEngine.Layer>> waits = new HashMap<>();
        JSONObject w = st.getJSONObject("waits");
        java.util.Iterator<String> wit = w.keys();
        while (wit.hasNext()) {
            String key = wit.next();
            waits.put(Integer.parseInt(key), parseLayers(w.getJSONArray(key)));
        }

        int topK = st.optInt("topK", 1);
        List<SolverEngine.SolvePlan> plans = SolverEngine.solveTopPlans(board, waits, score, target, mode, topK, stageNo > 0 ? stageNo : 7, false);

        if (jsonMode) {
            // Режим для analysis_worker: только JSON плана (формат resp_<id>.json в поле "plan").
            if (plans == null || plans.isEmpty()) {
                System.out.println("{\"status\":\"fail\",\"note\":\"план не найден (тупик?)\"}");
                return;
            }
            System.out.println(planToJson(plans.get(0)));
            return;
        }

        if (plans == null || plans.isEmpty()) {
            System.out.println("ПЛАН НЕ НАЙДЕН — возможно, тупик. Попробуй mode=survival или уточни состояние.");
            return;
        }
        for (SolverEngine.SolvePlan p : plans) {
            System.out.println("=== План rank=" + p.rank + " eval=" + String.format("%.1f", p.evalScore)
                    + " win=" + p.isWin + " finalScore=" + p.finalScore + "/" + target
                    + " gained=" + p.totalGainedScore + " combo=" + p.totalComboBonus
                    + " empty=" + p.finalEmptyCells);
            if (p.recommendReroll) System.out.println("  🔄 РЕКОМЕНДУЕТСЯ РЕРОЛЛ (перемешать руку): " + p.rerollReason);
            if (p.hammerCellId > 0) System.out.println("  🔨 МОЛОТОК по клетке #" + p.hammerCellId + ": " + p.hammerReasonRu);
            if (!p.suggestedMode.isEmpty() && !p.suggestedMode.equals(mode))
                System.out.println("  ⚠ Совет режима: " + p.suggestedModeTitleRu + " — " + p.suggestedModeReasonRu);
            if (p.predictedHandText != null && !p.predictedHandText.isEmpty())
                System.out.println("  🔮 Прогноз следующей руки: " + p.predictedHandText);
            if (!p.walledWarnings.isEmpty()) System.out.println("  ⚠ " + String.join("; ", p.walledWarnings));
            int n = 0;
            for (SolverEngine.StepMove sm : p.steps) {
                n++;
                System.out.println("  Ход " + n + ": слот #" + sm.slotId + " (" + layersText(sm.cardLayers)
                        + ") → клетка #" + sm.targetCellId + " [" + cellHuman(sm.targetCellId) + "]"
                        + " | +" + sm.gainedScore + " → счёт " + sm.scoreAfter
                        + (sm.unlockedCells != null && !sm.unlockedCells.isEmpty() ? " | 🔓 открывает " + sm.unlockedCells : ""));
            }
            if (p.steps.isEmpty()) System.out.println("  (нет ходов — план пустой)");
            System.out.println();
            if (topK <= 1) break;
        }
    }

    /** Сериализация плана в формат resp_<id>.json (читает AnalysisChannel.parsePlan в APK). */
    static String planToJson(SolverEngine.SolvePlan p) throws Exception {
        JSONObject po = new JSONObject();
        po.put("rank", p.rank);
        po.put("evalScore", p.evalScore);
        po.put("finalScore", p.finalScore);
        po.put("totalGainedScore", p.totalGainedScore);
        po.put("totalComboBonus", p.totalComboBonus);
        po.put("finalEmptyCells", p.finalEmptyCells);
        po.put("isWin", p.isWin);
        po.put("mergeProbNextHand", p.mergeProbNextHand);
        po.put("burstProbNextHand", p.burstProbNextHand);
        po.put("recommendReroll", p.recommendReroll);
        po.put("partialBeforeReroll", p.partialBeforeReroll);
        po.put("deadlockStopAll", p.deadlockStopAll);
        po.put("rerollReason", p.rerollReason != null ? p.rerollReason : "");
        po.put("hammerCellId", p.hammerCellId);
        po.put("hammerReasonRu", p.hammerReasonRu != null ? p.hammerReasonRu : "");
        po.put("suggestedMode", p.suggestedMode != null ? p.suggestedMode : "");
        po.put("suggestedModeTitleRu", p.suggestedModeTitleRu != null ? p.suggestedModeTitleRu : "");
        po.put("suggestedModeReasonRu", p.suggestedModeReasonRu != null ? p.suggestedModeReasonRu : "");
        po.put("suggestedModeUrgent", p.suggestedModeUrgent);
        po.put("predictedHandText", p.predictedHandText != null ? p.predictedHandText : "");
        org.json.JSONArray oc = new org.json.JSONArray();
        if (p.openColors != null) for (int c : p.openColors) oc.put(c);
        po.put("openColors", oc);
        org.json.JSONArray bc = new org.json.JSONArray();
        if (p.burstReadyColors != null) for (int c : p.burstReadyColors) bc.put(c);
        po.put("burstReadyColors", bc);
        org.json.JSONArray ww = new org.json.JSONArray();
        if (p.walledWarnings != null) for (String w : p.walledWarnings) ww.put(w);
        po.put("walledWarnings", ww);

        org.json.JSONArray stepsArr = new org.json.JSONArray();
        for (SolverEngine.StepMove sm : p.steps) {
            JSONObject so = new JSONObject();
            so.put("step", sm.stepNum);
            so.put("slotId", sm.slotId);
            so.put("targetCellId", sm.targetCellId);
            so.put("gainedScore", sm.gainedScore);
            so.put("scoreAfter", sm.scoreAfter);
            so.put("emptyCellsAfter", sm.emptyAfter);
            org.json.JSONArray cl = new org.json.JSONArray();
            if (sm.cardLayers != null) {
                for (SolverEngine.Layer l : sm.cardLayers) {
                    JSONObject lo = new JSONObject();
                    lo.put("colour", l.colour);
                    lo.put("count", l.count);
                    cl.put(lo);
                }
            }
            so.put("cardLayers", cl);
            org.json.JSONArray ul = new org.json.JSONArray();
            if (sm.unlockedCells != null) for (int u : sm.unlockedCells) ul.put(u);
            so.put("unlockedCells", ul);
            if (sm.boardAfter != null) {
                so.put("boardAfter", SolverEngine.serializeBoardCellsJson(sm.boardAfter));
            }
            stepsArr.put(so);
        }
        po.put("steps", stepsArr);

        JSONObject resp = new JSONObject();
        resp.put("status", "ok");
        resp.put("plan", po);
        return resp.toString();
    }
}
