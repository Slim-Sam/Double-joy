import ru.doublejoy.solver.SolverEngine;

import java.util.*;

/**
 * Standalone benchmark for SolverEngine.solveTopPlans (no org.json dependency).
 * Runs fixed positions across all 4 modes: fast, balanced, survival, deep.
 */
public class BenchMain {
    static class Pos {
        final String name;
        final int stageNo;
        final int curScore;
        final int targetScore;
        final SolverEngine.CellState[] board;
        final Map<Integer, List<SolverEngine.Layer>> waits;

        Pos(String name, int stageNo, int curScore, int targetScore,
            SolverEngine.CellState[] board, Map<Integer, List<SolverEngine.Layer>> waits) {
            this.name = name;
            this.stageNo = stageNo;
            this.curScore = curScore;
            this.targetScore = targetScore;
            this.board = board;
            this.waits = waits;
        }
    }

    static SolverEngine.CellState[] emptyHexBoard(int count) {
        SolverEngine.CellState[] b = new SolverEngine.CellState[SolverEngine.MAX_POS_COUNT + 1];
        for (int i = 0; i <= SolverEngine.MAX_POS_COUNT; i++) {
            b[i] = new SolverEngine.CellState(i, (i >= 1 && i <= count) ? 1 : 0);
        }
        return b;
    }

    static void put(SolverEngine.CellState[] b, int cell, int... colCntPairs) {
        b[cell].layers.clear();
        for (int i = 0; i < colCntPairs.length; i += 2) {
            b[cell].layers.add(new SolverEngine.Layer(colCntPairs[i], colCntPairs[i + 1]));
        }
        b[cell].normalize();
    }

    static List<SolverEngine.Layer> card(int... colCntPairs) {
        List<SolverEngine.Layer> ls = new ArrayList<>();
        for (int i = 0; i < colCntPairs.length; i += 2) {
            ls.add(new SolverEngine.Layer(colCntPairs[i], colCntPairs[i + 1]));
        }
        return ls;
    }

    static Map<Integer, List<SolverEngine.Layer>> hand(List<SolverEngine.Layer> c1,
                                                      List<SolverEngine.Layer> c2,
                                                      List<SolverEngine.Layer> c3) {
        Map<Integer, List<SolverEngine.Layer>> m = new LinkedHashMap<>();
        if (c1 != null) m.put(1, c1);
        if (c2 != null) m.put(2, c2);
        if (c3 != null) m.put(3, c3);
        return m;
    }

    static String moveSig(SolverEngine.SolvePlan p) {
        if (p == null || p.steps == null || p.steps.isEmpty()) return "EMPTY";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.steps.size(); i++) {
            SolverEngine.StepMove m = p.steps.get(i);
            if (i > 0) sb.append(",");
            sb.append("s").append(m.slotId).append("->").append(m.targetCellId);
        }
        return sb.toString();
    }

    static List<Pos> buildPositions() {
        List<Pos> list = new ArrayList<>();

        // P1: Stage 2 (inspired by stage2_22-180_newyear_full.png), open board, 3 cards
        SolverEngine.CellState[] b1 = emptyHexBoard(19);
        put(b1, 1, 3, 5, 1, 1);
        put(b1, 4, 4, 4);
        put(b1, 11, 5, 6);
        put(b1, 18, 6, 5);
        list.add(new Pos("P1_stage2_open", 2, 22, 180, b1, hand(
                card(5, 2, 4, 3),
                card(1, 3, 3, 2),
                card(6, 4)
        )));

        // P2: Stage 4, medium board (10 occupied / 9 empty)
        SolverEngine.CellState[] b2 = emptyHexBoard(19);
        put(b2, 1, 1, 4, 2, 2);
        put(b2, 2, 2, 5);
        put(b2, 4, 3, 4, 4, 2);
        put(b2, 5, 4, 6);
        put(b2, 8, 5, 3, 6, 3);
        put(b2, 9, 6, 5);
        put(b2, 12, 1, 3, 4, 3);
        put(b2, 13, 3, 5);
        put(b2, 16, 2, 4, 5, 2);
        put(b2, 18, 6, 4);
        list.add(new Pos("P2_stage4_mid", 4, 85, 260, b2, hand(
                card(4, 3, 1, 2),
                card(6, 2, 5, 3),
                card(2, 3, 3, 3)
        )));

        // P3: Stage 7, tight board (13 occupied / 6 empty) — triggers balanced auto-widen
        SolverEngine.CellState[] b3 = emptyHexBoard(19);
        put(b3, 1, 1, 5, 2, 3);
        put(b3, 2, 3, 4, 1, 2);
        put(b3, 3, 4, 5);
        put(b3, 4, 5, 4, 6, 2);
        put(b3, 5, 2, 6);
        put(b3, 7, 6, 5, 5, 2);
        put(b3, 8, 1, 4, 4, 2);
        put(b3, 9, 3, 5);
        put(b3, 11, 2, 4, 3, 2);
        put(b3, 12, 6, 4, 1, 3);
        put(b3, 14, 5, 5);
        put(b3, 16, 4, 4, 2, 2);
        put(b3, 18, 3, 3, 6, 3);
        list.add(new Pos("P3_stage7_tight", 7, 190, 420, b3, hand(
                card(1, 2, 6, 2, 5, 2),
                card(2, 3, 4, 3),
                card(3, 4, 1, 2)
        )));

        // P4: Stage 7, very tight (15 occupied / 4 empty), late game
        SolverEngine.CellState[] b4 = emptyHexBoard(19);
        for (int i = 1; i <= 15; i++) {
            int c1 = (i % 6) + 1;
            int c2 = ((i + 2) % 6) + 1;
            put(b4, i, c1, 3, c2, 2);
        }
        list.add(new Pos("P4_stage7_vtight", 7, 310, 420, b4, hand(
                card(1, 3, 4, 2),
                card(2, 2, 5, 3),
                card(3, 4, 6, 1)
        )));

        return list;
    }

    public static void main(String[] args) {
        SolverEngine.setActiveGameId(2);
        List<Pos> positions = buildPositions();
        String[] modes = {"fast", "balanced", "survival", "deep"};

        // Warmup JIT
        for (int w = 0; w < 2; w++) {
            Pos p0 = positions.get(0);
            SolverEngine.solveTopPlans(p0.board, p0.waits, p0.curScore, p0.targetScore, "fast", 3, p0.stageNo, false);
        }

        System.out.println("========================================================================================================");
        System.out.println("BenchMain — Double-joy SolverEngine (gameId=2)");
        System.out.printf("%-18s | %-8s | %7s | %7s | %7s | %7s | %7s | %7s | %6s | %10s | %-28s%n",
                "position", "mode", "time_ms", "budget", "timeout", "nodes", "dedup", "predLen", "brkIdx", "finalScore", "best_move_sig");
        System.out.println("------------------------------------------------------------------------------------------------------------------------------------------");

        long totalMs = 0;
        for (Pos p : positions) {
            for (String mode : modes) {
                long t0 = System.nanoTime();
                List<SolverEngine.SolvePlan> plans = SolverEngine.solveTopPlans(
                        p.board, p.waits, p.curScore, p.targetScore, mode, 3, p.stageNo, false
                );
                long dtMs = (System.nanoTime() - t0) / 1_000_000L;
                totalMs += dtMs;
                SolverEngine.SolvePlan best = plans.isEmpty() ? null : plans.get(0);
                int fs = best != null ? best.finalScore : -1;
                System.out.printf("%-18s | %-8s | %7d | %7d | %7s | %7d | %7d | %7d | %6d | %10d | %-28s%n",
                        p.name, mode, dtMs,
                        SolverEngine.sLastBudgetMs,
                        SolverEngine.sLastTimedOut ? "YES" : "no",
                        SolverEngine.sLastNodesEvaluated,
                        SolverEngine.sLastDedupSkipped,
                        SolverEngine.sLastPredChainLen,
                        SolverEngine.sLastPredBreakIdx,
                        fs, moveSig(best));
            }
        }
        System.out.println("--------------------------------------------------------------------------------------------------------");
        System.out.println("TOTAL_MS=" + totalMs);
        System.out.println("========================================================================================================");
    }
}
