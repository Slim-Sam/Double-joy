import ru.doublejoy.solver.SolverEngine;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Vision test harness for real Stage 2 screenshots from 2026-12-28 session log.
 * Runs pure-Java SolverEngine.analyzeHeaderAndHandArgb and analyzeScreenshotArgb.
 */
public class VisionTestMain {
    static int[] loadArgb(String path, int[] wh) throws Exception {
        BufferedImage img = ImageIO.read(new File(path));
        if (img == null) throw new IllegalStateException("Cannot read image: " + path);
        int w = img.getWidth();
        int h = img.getHeight();
        wh[0] = w;
        wh[1] = h;
        return img.getRGB(0, 0, w, h, null, 0, w);
    }

    static double borderRedDominance(int[] px, int w, int h) {
        int band = Math.max(2, w / 30);
        double sum = 0;
        long cnt = 0;
        for (int y = 0; y < h; y += 2) {
            int row = y * w;
            for (int x = 0; x < band; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                sum += (r - Math.max(g, b));
                cnt++;
            }
            for (int x = w - band; x < w; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                sum += (r - Math.max(g, b));
                cnt++;
            }
        }
        return cnt > 0 ? sum / cnt : 0.0;
    }

    static Map<Integer, SolverEngine.StageCfg> buildMinimalStages() {
        Map<Integer, SolverEngine.StageCfg> m = new HashMap<>();
        int[] targets = {0, 120, 180, 300, 350, 400, 400, 450, 500, 550, 600, 650, 700, 750, 800, 850, 900};
        for (int i = 1; i <= 16; i++) {
            SolverEngine.StageCfg sc = new SolverEngine.StageCfg();
            sc.stageNo = i;
            sc.targetScore = targets[i];
            if (i == 2) {
                // Real stage 2 cells from double_joy_android_apk/assets/stages_config.json (boardId=511, boardType=1, 19 cells)
                sc.boardType = 1;
                int[] st2Cells = {2, 3, 4, 9, 10, 11, 12, 15, 16, 17, 18, 19, 23, 24, 25, 26, 30, 31, 32};
                for (int cid : st2Cells) {
                    SolverEngine.StageCellCfg cc = new SolverEngine.StageCellCfg();
                    cc.cellId = cid;
                    sc.cells.add(cc);
                }
            }
            m.put(i, sc);
        }
        return m;
    }

    static final int[] ST2_CELLS = {2, 3, 4, 9, 10, 11, 12, 15, 16, 17, 18, 19, 23, 24, 25, 26, 30, 31, 32};

    static String truthMove9(int cid) {
        switch (cid) {
            case 2: return "4x3";
            case 15: return "3x4->1x2";
            case 19: return "6x5";
            case 31: return "5x8";
            default: return "empty";
        }
    }

    static int countGrey7(SolverEngine.VisionOutput vo, List<Integer> foundCells) {
        if (vo == null || vo.cells == null) return 0;
        int cnt = 0;
        for (int cid : ST2_CELLS) {
            if (cid >= vo.cells.length || vo.cells[cid] == null || vo.cells[cid].layers == null) continue;
            for (SolverEngine.Layer l : vo.cells[cid].layers) {
                if (l != null && l.colour == 7) { cnt++; foundCells.add(cid); break; }
            }
        }
        return cnt;
    }

    static int printTruthDiff(String label, SolverEngine.VisionOutput vo) {
        int diffs = 0;
        for (int cid : ST2_CELLS) {
            String got = (vo != null && vo.cells != null && cid < vo.cells.length && vo.cells[cid] != null)
                    ? fmtCell(vo.cells[cid].layers) : "empty";
            String exp = truthMove9(cid);
            if (!got.equals(exp)) {
                diffs++;
                System.out.printf("  TRUTH_DIFF %s cell#%02d: got=[%s] exp_move9=[%s]%n", label, cid, got, exp);
            }
        }
        System.out.printf("TRUTH_DIFF_%s=%d%n", label, diffs);
        return diffs;
    }

    static int[] downscaleNearest(int[] px, int w, int h, int targetW, int[] outWH) {
        int tw = targetW;
        int th = Math.max(1, (int) Math.round((double) h * tw / w));
        outWH[0] = tw;
        outWH[1] = th;
        int[] out = new int[tw * th];
        for (int y = 0; y < th; y++) {
            int sy = Math.min(h - 1, (y * h) / th);
            int sRow = sy * w;
            int dRow = y * tw;
            for (int x = 0; x < tw; x++) {
                int sx = Math.min(w - 1, (x * w) / tw);
                out[dRow + x] = px[sRow + sx];
            }
        }
        return out;
    }

    static int countOccupied(SolverEngine.VisionOutput vo) {
        if (vo == null || vo.cells == null) return 0;
        int occ = 0;
        for (int cid : ST2_CELLS) {
            if (cid < vo.cells.length && vo.cells[cid] != null && vo.cells[cid].layers != null && !vo.cells[cid].layers.isEmpty()) {
                occ++;
            }
        }
        return occ;
    }

    static int countTruthDiffQuiet(SolverEngine.VisionOutput vo) {
        int diffs = 0;
        for (int cid : ST2_CELLS) {
            String got = (vo != null && vo.cells != null && cid < vo.cells.length && vo.cells[cid] != null)
                    ? fmtCell(vo.cells[cid].layers) : "empty";
            if (!got.equals(truthMove9(cid))) diffs++;
        }
        return diffs;
    }

    static SolverEngine.CellState[] buildTruthBoard(SolverEngine.StageCfg st2) {
        SolverEngine.CellState[] truth = SolverEngine.createStageBoard(st2, 22);
        truth[2].layers.add(new SolverEngine.Layer(4, 3));
        truth[15].layers.add(new SolverEngine.Layer(3, 4));
        truth[15].layers.add(new SolverEngine.Layer(1, 2));
        truth[19].layers.add(new SolverEngine.Layer(6, 5));
        truth[31].layers.add(new SolverEngine.Layer(5, 8));
        return truth;
    }

    static void runPhonePath(String label, int[] px, int w, int h, SolverEngine.CellState[] truth,
                             Map<Integer, SolverEngine.StageCfg> stages) {
        try {
            int[] wh540 = new int[2];
            int[] px540 = downscaleNearest(px, w, h, 540, wh540);
            SolverEngine.BoardDiffResult res = SolverEngine.computeOrMergeBoardDiffFromArgb(
                    px540, wh540[0], wh540[1], truth, 2, 22, 0,
                    null, null, stages, null, null, null, null
            );
            int occFull = 0;
            if (res.fullScannedBoard != null) {
                for (int cid : ST2_CELLS) {
                    List<SolverEngine.Layer> ls = res.fullScannedBoard.get(cid);
                    if (ls != null && !ls.isEmpty()) occFull++;
                }
            }
            int diffCount = (res.diffs != null) ? res.diffs.size() : 0;
            System.out.printf("PHONE_PATH_%s: rotationDeg=%d invalidFrame=%b diffs=%d occFull=%d%n",
                    label, res.rotationDeg, res.invalidFrame, diffCount, occFull);
            if (res.diffs != null) {
                for (SolverEngine.BoardCellDiff d : res.diffs) {
                    System.out.printf("  PHONE_DIFF_%s cell#%02d: app=[%s] game=[%s]%n",
                            label, d.cellId, fmtCell(d.appLayers), fmtCell(d.gameLayers));
                }
            }
        } catch (Throwable t) {
            System.out.printf("PHONE_PATH_ERROR_%s=%s: %s%n", label, t.getClass().getName(), t.getMessage());
        }
    }

    static void printBoardTable(String label, SolverEngine.VisionOutput vo) {
        System.out.printf("--- PER-CELL TABLE %s ---%n", label);
        if (vo == null || vo.cells == null) { System.out.println("  (no cells)"); return; }
        for (int cid : ST2_CELLS) {
            String s = (cid < vo.cells.length && vo.cells[cid] != null) ? fmtCell(vo.cells[cid].layers) : "empty";
            System.out.printf("  cell#%02d: %s%n", cid, s);
        }
    }

    static String fmtCell(List<SolverEngine.Layer> ls) {
        if (ls == null || ls.isEmpty()) return "empty";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ls.size(); i++) {
            if (i > 0) sb.append("->");
            sb.append(ls.get(i).colour).append("x").append(ls.get(i).count);
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        Map<Integer, SolverEngine.StageCfg> stages = buildMinimalStages();
        String[] files = {
                "double_joy_android_apk/fixtures/stage2_017.jpg",
                "double_joy_android_apk/fixtures/stage2_027.jpg",
                "double_joy_android_apk/fixtures/stage2_028.jpg"
        };
        System.out.println("=== VisionTestMain: stage2 fixtures ===");
        SolverEngine.VisionOutput hh17 = null;
        for (int i = 0; i < files.length; i++) {
            String f = files[i];
            int[] wh = new int[2];
            int[] px = loadArgb(f, wh);
            double rDom = borderRedDominance(px, wh[0], wh[1]);
            SolverEngine.VisionOutput hh = SolverEngine.analyzeHeaderAndHandArgb(px, wh[0], wh[1], null, stages);
            if (i == 0) hh17 = hh;
            System.out.printf("%s  size=%dx%d  borderRDom=%.1f  stage=%d  score=%d  target=%d%n",
                    new File(f).getName(), wh[0], wh[1], rDom,
                    hh.detectedStageNo, hh.detectedScore, hh.detectedTargetScore);
        }

        // Compare board reads for 017, 027 vs 028
        int[] wh17 = new int[2], wh27 = new int[2], wh28 = new int[2];
        int[] px17 = loadArgb(files[0], wh17);
        int[] px27 = loadArgb(files[1], wh27);
        int[] px28 = loadArgb(files[2], wh28);
        SolverEngine.StageCfg st2 = stages.get(2);
        SolverEngine.VisionOutput b17 = SolverEngine.analyzeScreenshotArgb(px17, wh17[0], wh17[1], st2, 22, 0, null, null, stages);
        SolverEngine.VisionOutput b27 = SolverEngine.analyzeScreenshotArgb(px27, wh27[0], wh27[1], st2, 22, 0, null, null, stages);
        SolverEngine.VisionOutput b28 = SolverEngine.analyzeScreenshotArgb(px28, wh28[0], wh28[1], st2, 22, 0, null, null, stages);
        printBoardTable("stage2_017", b17);
        printBoardTable("stage2_027", b27);
        printBoardTable("stage2_028", b28);
        java.util.List<Integer> g17Cells = new java.util.ArrayList<>();
        java.util.List<Integer> g27Cells = new java.util.ArrayList<>();
        java.util.List<Integer> g28Cells = new java.util.ArrayList<>();
        int g17 = countGrey7(b17, g17Cells), g27 = countGrey7(b27, g27Cells), g28 = countGrey7(b28, g28Cells);
        System.out.printf("GREY_7_COUNT: 017=%d %s  027=%d %s  028=%d %s%n", g17, g17Cells, g27, g27Cells, g28, g28Cells);
        int diffs = 0;
        if (b27.cells != null && b28.cells != null) {
            int n = Math.min(b27.cells.length, b28.cells.length);
            for (int c = 1; c < n; c++) {
                String s27 = (b27.cells[c] == null) ? "empty" : fmtCell(b27.cells[c].layers);
                String s28 = (b28.cells[c] == null) ? "empty" : fmtCell(b28.cells[c].layers);
                if (!s27.equals(s28)) {
                    diffs++;
                    System.out.printf("  DIFF cell#%d: 027=[%s] vs 028=[%s]%n", c, s27, s28);
                }
            }
        }
        System.out.printf("BOARD_DIFF_027_VS_028=%d%n", diffs);
        printTruthDiff("017", b17);
        printTruthDiff("027", b27);
        printTruthDiff("028", b28);
        System.out.printf("RED_VIGNETTE: 017=%b (%.1f) 027=%b (%.1f) 028=%b (%.1f)%n",
                b17.isUnstableRedVignette, SolverEngine.borderRedDominance(px17, wh17[0], wh17[1]),
                b27.isUnstableRedVignette, SolverEngine.borderRedDominance(px27, wh27[0], wh27[1]),
                b28.isUnstableRedVignette, SolverEngine.borderRedDominance(px28, wh28[0], wh28[1]));

        // STEP 1: phone path (540w) + 6-angle sweep on 028 (metrics only, no assertions)
        SolverEngine.CellState[] truth = buildTruthBoard(st2);
        runPhonePath("017", px17, wh17[0], wh17[1], truth, stages);
        runPhonePath("028", px28, wh28[0], wh28[1], truth, stages);
        int[] sweepRots = {0, 60, 120, 180, 240, 300};
        for (int rot : sweepRots) {
            SolverEngine.VisionOutput sr = SolverEngine.analyzeScreenshotArgb(px28, wh28[0], wh28[1], st2, 22, rot, null, null, stages);
            System.out.printf("ROT_SWEEP_028 rot=%d occupied=%d TRUTH_DIFF=%d%n",
                    rot, countOccupied(sr), countTruthDiffQuiet(sr));
        }

        java.util.List<String> fails = new java.util.ArrayList<>();
        if (hh17 == null || hh17.detectedStageNo != 2 || hh17.detectedScore != 22 || hh17.detectedTargetScore != 180) {
            fails.add("header 017 expected stage=2 score=22 target=180, got stage="
                    + (hh17 != null ? hh17.detectedStageNo : -1)
                    + " score=" + (hh17 != null ? hh17.detectedScore : -1)
                    + " target=" + (hh17 != null ? hh17.detectedTargetScore : -1));
        }
        if (b17.isUnstableRedVignette) fails.add("RED_VIGNETTE 017 expected false, got true");
        if (!b27.isUnstableRedVignette) fails.add("RED_VIGNETTE 027 expected true, got false");
        if (b28.isUnstableRedVignette) fails.add("RED_VIGNETTE 028 expected false, got true");
        if (g17 != 0) fails.add("GREY_7_COUNT 017 expected 0, got " + g17 + " cells=" + g17Cells);
        if (g27 != 0) fails.add("GREY_7_COUNT 027 expected 0, got " + g27 + " cells=" + g27Cells);
        if (g28 != 0) fails.add("GREY_7_COUNT 028 expected 0, got " + g28 + " cells=" + g28Cells);
        if (!fails.isEmpty()) {
            for (String fmsg : fails) System.out.println("VISION_ASSERT_FAIL: " + fmsg);
            throw new AssertionError("VISION FAIL (" + fails.size() + " assertion(s))");
        }
        System.out.println("VISION_TEST_PASS=1");
    }
}
