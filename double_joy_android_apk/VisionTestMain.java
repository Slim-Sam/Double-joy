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
        int[] targets = {0, 80, 180, 300, 350, 400, 400, 450, 500, 550, 600, 600, 600, 600, 600, 600, 600};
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
            if (i == 3) {
                // Real stage 3 cells from stages_config.json (boardType=4, 16 cells, lock #16 unlockCellScore=20)
                sc.boardType = 4;
                int[] st3Cells = {1, 2, 3, 4, 8, 9, 10, 11, 15, 16, 17, 18, 22, 23, 24, 25};
                for (int cid : st3Cells) {
                    SolverEngine.StageCellCfg cc = new SolverEngine.StageCellCfg();
                    cc.cellId = cid;
                    if (cid == 16) cc.unlockCellScore = 20;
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

    static int printTruthDiff(String label, SolverEngine.VisionOutput vo, SolverEngine.CellState[] truthBoard) {
        int diffs = 0;
        for (int cid : ST2_CELLS) {
            String got = (vo != null && vo.cells != null && cid < vo.cells.length && vo.cells[cid] != null)
                    ? fmtCell(vo.cells[cid].layers) : "empty";
            String exp = (cid < truthBoard.length && truthBoard[cid] != null) ? fmtCell(truthBoard[cid].layers) : "empty";
            if (!got.equals(exp)) {
                diffs++;
                System.out.printf("  TRUTH_DIFF %s cell#%02d: got=[%s] exp=[%s]%n", label, cid, got, exp);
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

    static int countTruthDiffVs(SolverEngine.VisionOutput vo, SolverEngine.CellState[] truthBoard) {
        int diffs = 0;
        for (int cid : ST2_CELLS) {
            String got = (vo != null && vo.cells != null && cid < vo.cells.length && vo.cells[cid] != null)
                    ? fmtCell(vo.cells[cid].layers) : "empty";
            String exp = (cid < truthBoard.length && truthBoard[cid] != null) ? fmtCell(truthBoard[cid].layers) : "empty";
            if (!got.equals(exp)) diffs++;
        }
        return diffs;
    }

    static int countTruthDiffExcl(SolverEngine.VisionOutput vo, java.util.Set<Integer> excl) {
        int diffs = 0;
        for (int cid : ST2_CELLS) {
            if (excl != null && excl.contains(cid)) continue;
            String got = (vo != null && vo.cells != null && cid < vo.cells.length && vo.cells[cid] != null)
                    ? fmtCell(vo.cells[cid].layers) : "empty";
            if (!got.equals(truthMove9(cid))) diffs++;
        }
        return diffs;
    }

    static int runPhonePath(String label, int[] px, int w, int h, SolverEngine.CellState[] truth,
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
                for (SolverEngine.CellDiff d : res.diffs) {
                    System.out.printf("  PHONE_DIFF_%s cell#%02d: app=[%s] game=[%s]%n",
                            label, d.cellId, fmtCell(d.appLayers), fmtCell(d.gameLayers));
                }
            }
            return diffCount;
        } catch (Throwable t) {
            System.out.printf("PHONE_PATH_ERROR_%s=%s: %s%n", label, t.getClass().getName(), t.getMessage());
            return -1;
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

    static SolverEngine.CellState[] simPlace(SolverEngine.CellState[] board, int cid, int[]... cc) {
        java.util.List<SolverEngine.Layer> card = new java.util.ArrayList<>();
        for (int[] p : cc) card.add(new SolverEngine.Layer(p[0], p[1]));
        SolverEngine.SimResult r = SolverEngine.simulatePlaceCard(board, card, cid, 22);
        return (r != null && r.newCells != null) ? r.newCells : board;
    }

    static void printTruthMoveTable(String label, SolverEngine.CellState[] b) {
        StringBuilder sb = new StringBuilder();
        if (b != null) {
            for (int cid = 0; cid < b.length; cid++) {
                if (b[cid] != null && b[cid].layers != null && !b[cid].layers.isEmpty()) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append("cell#").append(String.format("%02d", cid)).append("=[").append(fmtCell(b[cid].layers)).append(']');
                }
            }
        }
        System.out.printf("%s:%s%s%n", label, sb.length() > 0 ? " " : " (all empty)", sb);
    }

    /** move number by HHMMSS token from session-log screen names; -2 = pre-battle, -1 = unknown. */
    static int parseMoveFromName(String name) {
        String[] parts = name.split("_");
        String tod = null;
        for (int i = 1; i < parts.length; i++) { // parts[0] is the log prefix (s232726 / s004231)
            if (parts[i].matches("\\d{6}")) { tod = parts[i]; break; }
        }
        if (tod == null) return -1;
        switch (tod) {
            case "232057": case "232110": case "232157": case "232202": case "232223": return 9;
            case "232231": return 10;
            case "232311": case "232335": case "232339": case "232345": return 11;
            case "232513": return 12;
            case "004130": return -2;
            case "004145": case "004159": case "004209": case "004218": return 15;
            default: return -1;
        }
    }

    static String md5hex(java.io.File f) throws Exception {
        byte[] data = java.nio.file.Files.readAllBytes(f.toPath());
        byte[] d = java.security.MessageDigest.getInstance("MD5").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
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
        // Truth boards by move from simulator (base move9 f9 is the only hand-written stack set):
        // move10 = seq12@18 [(6,3)]; move11 = seq10@10 [(5,2),(4,4)]; move12 = seq11@30 [(3,6)];
        // move15 = seq13@26 [(6,5)], seq15@9 [(5,3),(4,3)], seq14@12 [(6,3)]
        SolverEngine.CellState[] truth = buildTruthBoard(st2);
        printTruthMoveTable("TRUTH_MOVE9", truth);
        SolverEngine.CellState[] t10 = simPlace(truth, 18, new int[]{6, 3});
        printTruthMoveTable("TRUTH_MOVE10", t10);
        SolverEngine.CellState[] t11 = simPlace(t10, 10, new int[]{5, 2}, new int[]{4, 4});
        printTruthMoveTable("TRUTH_MOVE11", t11);
        SolverEngine.CellState[] t12 = simPlace(t11, 30, new int[]{3, 6});
        printTruthMoveTable("TRUTH_MOVE12", t12);
        SolverEngine.CellState[] t15 = simPlace(t12, 26, new int[]{6, 5});
        t15 = simPlace(t15, 9, new int[]{5, 3}, new int[]{4, 3});
        t15 = simPlace(t15, 12, new int[]{6, 3});
        printTruthMoveTable("TRUTH_MOVE15", t15);
        java.util.Map<Integer, SolverEngine.CellState[]> truthByMove = new HashMap<>();
        truthByMove.put(9, truth);
        truthByMove.put(10, t10);
        truthByMove.put(11, t11);
        truthByMove.put(12, t12);
        truthByMove.put(15, t15);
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
        int d17 = printTruthDiff("017", b17, t11);
        int d27 = printTruthDiff("027", b27, t11);
        int d28 = printTruthDiff("028", b28, t11);
        System.out.printf("RED_VIGNETTE: 017=%b (%.1f) 027=%b (%.1f) 028=%b (%.1f)%n",
                b17.isUnstableRedVignette, SolverEngine.borderRedDominance(px17, wh17[0], wh17[1]),
                b27.isUnstableRedVignette, SolverEngine.borderRedDominance(px27, wh27[0], wh27[1]),
                b28.isUnstableRedVignette, SolverEngine.borderRedDominance(px28, wh28[0], wh28[1]));

        // STEP 1: phone path (540w) + 6-angle sweep on 028 (metrics only, no assertions)
        int phoneDiffs17 = runPhonePath("017", px17, wh17[0], wh17[1], truth, stages);
        int phoneDiffs28 = runPhonePath("028", px28, wh28[0], wh28[1], truth, stages);
        int[] sweepRots = {0, 60, 120, 180, 240, 300};
        for (int rot : sweepRots) {
            SolverEngine.VisionOutput sr = SolverEngine.analyzeScreenshotArgb(px28, wh28[0], wh28[1], st2, 22, rot, null, null, stages);
            System.out.printf("ROT_SWEEP_028 rot=%d occupied=%d TRUTH_DIFF=%d%n",
                    rot, countOccupied(sr), countTruthDiffQuiet(sr));
        }

        // STEP 2: bestRot=300 (from Step 1 bench_output_4de62a4.txt) — raw tables + 540w sweep
        int bestRot = 300;
        SolverEngine.VisionOutput r17 = SolverEngine.analyzeScreenshotArgb(px17, wh17[0], wh17[1], st2, 22, bestRot, null, null, stages);
        SolverEngine.VisionOutput r27 = SolverEngine.analyzeScreenshotArgb(px27, wh27[0], wh27[1], st2, 22, bestRot, null, null, stages);
        SolverEngine.VisionOutput r28 = SolverEngine.analyzeScreenshotArgb(px28, wh28[0], wh28[1], st2, 22, bestRot, null, null, stages);
        printBoardTable("ROTATED_TABLE_017_rot" + bestRot, r17);
        int tdRot17 = countTruthDiffQuiet(r17);
        System.out.printf("TRUTH_DIFF_ROTATED_017=%d%n", tdRot17);
        printBoardTable("ROTATED_TABLE_027_rot" + bestRot, r27);
        int tdRot27 = countTruthDiffQuiet(r27);
        System.out.printf("TRUTH_DIFF_ROTATED_027=%d%n", tdRot27);
        printBoardTable("ROTATED_TABLE_028_rot" + bestRot, r28);
        int tdRot28 = countTruthDiffQuiet(r28);
        System.out.printf("TRUTH_DIFF_ROTATED_028=%d%n", tdRot28);

        int[] wh28_540 = new int[2];
        int[] px28_540 = downscaleNearest(px28, wh28[0], wh28[1], 540, wh28_540);
        for (int rot : sweepRots) {
            SolverEngine.VisionOutput sr540 = SolverEngine.analyzeScreenshotArgb(px28_540, wh28_540[0], wh28_540[1], st2, 22, rot, null, null, stages);
            System.out.printf("ROT_SWEEP540_028 rot=%d occupied=%d TRUTH_DIFF=%d%n",
                    rot, countOccupied(sr540), countTruthDiffQuiet(sr540));
        }

        // STEP 3: occlusion check at rot=0 and bestRot=300
        Map<Integer, List<SolverEngine.Layer>> truthMap = new HashMap<>();
        for (int cid : ST2_CELLS) {
            truthMap.put(cid, new java.util.ArrayList<>(truth[cid].layers));
        }
        java.util.List<Integer> occ0 = new java.util.ArrayList<>();
        java.util.List<Integer> occBest = new java.util.ArrayList<>();
        for (int cid : ST2_CELLS) {
            if (SolverEngine.findFrontBlockerAtAngle(st2, 0, cid, truthMap) >= 0) occ0.add(cid);
            if (SolverEngine.findFrontBlockerAtAngle(st2, bestRot, cid, truthMap) >= 0) occBest.add(cid);
        }
        System.out.printf("OCCLUDED rot=0 cells=%s%n", occ0);
        System.out.printf("OCCLUDED rot=%d cells=%s%n", bestRot, occBest);
        java.util.Set<Integer> occBestSet = new java.util.HashSet<>(occBest);
        int excl17 = countTruthDiffExcl(r17, occBestSet);
        int excl27 = countTruthDiffExcl(r27, occBestSet);
        int excl28 = countTruthDiffExcl(r28, occBestSet);
        System.out.printf("TRUTH_DIFF_EXCL_OCCLUDED: 017=%d 027=%d 028=%d (excl=%s)%n", excl17, excl27, excl28, occBest);

        // STEP 4: numeric summary
        System.out.printf("C_SUMMARY: bestRot=%d bestTruthDiff028=%d phoneDiffs017=%d phoneDiffs028=%d occludedBest=%s%n",
                bestRot, tdRot28, phoneDiffs17, phoneDiffs28, occBest);

        // STEP 5: calibration grid-search on 028 at native 640px (metrics only, no assertions)
        // rot in {0,180}; centerX in {0.48,0.50,0.52}; centerY in {0.401,0.431,0.461};
        // scaleX in {0.128,0.1368,0.146}; scaleY = scaleX * (640.0/1138.0) * 1.012
        double[] gridCxs = {0.48, 0.50, 0.52};
        double[] gridCys = {0.401, 0.431, 0.461};
        double[] gridScs = {0.128, 0.1368, 0.146};
        int[] gridRots = {0, 180};
        java.util.List<double[]> calibResults = new java.util.ArrayList<>(); // {rot,cx,cy,sc,occupied,truthDiff}
        for (int rot : gridRots) {
            for (double cx : gridCxs) {
                for (double cy : gridCys) {
                    for (double sc : gridScs) {
                        SolverEngine.Calibration calib = new SolverEngine.Calibration();
                        calib.centerX = cx;
                        calib.centerY = cy;
                        calib.scaleX = sc;
                        calib.scaleY = sc * (640.0 / 1138.0) * 1.012;
                        int occ, td;
                        try {
                            SolverEngine.VisionOutput gv = SolverEngine.analyzeScreenshotArgb(
                                    px28, wh28[0], wh28[1], st2, 22, rot, calib, null, stages);
                            occ = countOccupied(gv);
                            td = countTruthDiffQuiet(gv);
                        } catch (Throwable t) {
                            occ = -1;
                            td = -1;
                        }
                        System.out.printf("CALIB_GRID rot=%d cx=%.2f cy=%.3f sc=%.4f occupied=%d TRUTH_DIFF=%d%n",
                                rot, cx, cy, sc, occ, td);
                        if (td >= 0) calibResults.add(new double[]{rot, cx, cy, sc, occ, td});
                    }
                }
            }
        }
        calibResults.sort((a, b) -> Double.compare(a[5], b[5]));
        for (int i = 0; i < Math.min(5, calibResults.size()); i++) {
            double[] r = calibResults.get(i);
            System.out.printf("CALIB_BEST rank=%d rot=%d cx=%.2f cy=%.3f sc=%.4f TRUTH_DIFF=%d%n",
                    i + 1, (int) r[0], r[1], r[2], r[3], (int) r[5]);
        }
        if (!calibResults.isEmpty()) {
            double[] best = calibResults.get(0);
            SolverEngine.Calibration bestCalib = new SolverEngine.Calibration();
            bestCalib.centerX = best[1];
            bestCalib.centerY = best[2];
            bestCalib.scaleX = best[3];
            bestCalib.scaleY = best[3] * (640.0 / 1138.0) * 1.012;
            try {
                SolverEngine.VisionOutput gv17 = SolverEngine.analyzeScreenshotArgb(
                        px17, wh17[0], wh17[1], st2, 22, (int) best[0], bestCalib, null, stages);
                System.out.printf("CALIB_BEST_017_TRUTH_DIFF=%d%n", countTruthDiffQuiet(gv17));
            } catch (Throwable t) {
                System.out.println("CALIB_BEST_017_TRUTH_DIFF=-1");
            }
        }

        // STEP 6: fine calibration grid on 028, rot=0 only (metrics only, no assertions)
        // cx in {0.49,0.50,0.51}; cy in {0.461..0.501}; scaleX in {0.132,0.1368,0.142};
        // scaleY = scaleX * (640.0/1138.0) * 1.012
        double[] fineCxs = {0.49, 0.50, 0.51};
        double[] fineCys = {0.461, 0.471, 0.481, 0.491, 0.501};
        double[] fineScs = {0.132, 0.1368, 0.142};
        java.util.List<double[]> calib2Results = new java.util.ArrayList<>(); // {cx,cy,sc,occupied,truthDiff}
        for (double cx : fineCxs) {
            for (double cy : fineCys) {
                for (double sc : fineScs) {
                    SolverEngine.Calibration calib = new SolverEngine.Calibration();
                    calib.centerX = cx;
                    calib.centerY = cy;
                    calib.scaleX = sc;
                    calib.scaleY = sc * (640.0 / 1138.0) * 1.012;
                    int occ, td;
                    try {
                        SolverEngine.VisionOutput gv = SolverEngine.analyzeScreenshotArgb(
                                px28, wh28[0], wh28[1], st2, 22, 0, calib, null, stages);
                        occ = countOccupied(gv);
                        td = countTruthDiffQuiet(gv);
                    } catch (Throwable t) {
                        occ = -1;
                        td = -1;
                    }
                    System.out.printf("CALIB_GRID2 rot=0 cx=%.2f cy=%.3f sc=%.4f occupied=%d TRUTH_DIFF=%d%n",
                            cx, cy, sc, occ, td);
                    if (td >= 0) calib2Results.add(new double[]{cx, cy, sc, occ, td});
                }
            }
        }
        calib2Results.sort((a, b) -> Double.compare(a[4], b[4]));
        for (int i = 0; i < Math.min(5, calib2Results.size()); i++) {
            double[] r = calib2Results.get(i);
            System.out.printf("CALIB_BEST2 rank=%d cx=%.2f cy=%.3f sc=%.4f TRUTH_DIFF=%d%n",
                    i + 1, r[0], r[1], r[2], (int) r[4]);
        }
        if (!calib2Results.isEmpty()) {
            double[] best2 = calib2Results.get(0);
            SolverEngine.Calibration bestCalib2 = new SolverEngine.Calibration();
            bestCalib2.centerX = best2[0];
            bestCalib2.centerY = best2[1];
            bestCalib2.scaleX = best2[2];
            bestCalib2.scaleY = best2[2] * (640.0 / 1138.0) * 1.012;
            try {
                SolverEngine.VisionOutput gv17b = SolverEngine.analyzeScreenshotArgb(
                        px17, wh17[0], wh17[1], st2, 22, 0, bestCalib2, null, stages);
                System.out.printf("CALIB_BEST2_017_TRUTH_DIFF=%d%n", countTruthDiffQuiet(gv17b));
            } catch (Throwable t) {
                System.out.println("CALIB_BEST2_017_TRUTH_DIFF=-1");
            }
            try {
                SolverEngine.VisionOutput gv27b = SolverEngine.analyzeScreenshotArgb(
                        px27, wh27[0], wh27[1], st2, 22, 0, bestCalib2, null, stages);
                System.out.printf("CALIB_BEST2_027_TRUTH_DIFF=%d%n", countTruthDiffQuiet(gv27b));
            } catch (Throwable t) {
                System.out.println("CALIB_BEST2_027_TRUTH_DIFF=-1");
            }
            try {
                SolverEngine.VisionOutput gv28b = SolverEngine.analyzeScreenshotArgb(
                        px28, wh28[0], wh28[1], st2, 22, 0, bestCalib2, null, stages);
                printBoardTable("CALIB_BEST2_TABLE_028", gv28b);
            } catch (Throwable t) {
                System.out.println("CALIB_BEST2_TABLE_028_ERROR=" + t.getClass().getName());
            }
        }

        // STEP 7 (revised): joint angle sweep at best calib against simulator truths move11/move12 (metrics only)
        // best calib from bench_output_f780f0b.txt CALIB_BEST2 rank=1: rot=0 cx=0.49 cy=0.461 sc=0.132
        // frames 017/027/028 are move11 per session.log 232726 (seq12@18 and seq10@10 played, seq11@30 not yet)
        SolverEngine.Calibration bestCalibB = new SolverEngine.Calibration();
        bestCalibB.centerX = 0.49;
        bestCalibB.centerY = 0.461;
        bestCalibB.scaleX = 0.132;
        bestCalibB.scaleY = 0.132 * (640.0 / 1138.0) * 1.012;
        int ta17 = -1, tb17 = -1, ta27 = -1, tb27 = -1;
        try {
            SolverEngine.VisionOutput v17 = SolverEngine.analyzeScreenshotArgb(px17, wh17[0], wh17[1], st2, 22, 0, bestCalibB, null, stages);
            ta17 = countTruthDiffVs(v17, t11);
            tb17 = countTruthDiffVs(v17, t12);
        } catch (Throwable t) { /* metrics only */ }
        try {
            SolverEngine.VisionOutput v27 = SolverEngine.analyzeScreenshotArgb(px27, wh27[0], wh27[1], st2, 22, 0, bestCalibB, null, stages);
            ta27 = countTruthDiffVs(v27, t11);
            tb27 = countTruthDiffVs(v27, t12);
        } catch (Throwable t) { /* metrics only */ }
        System.out.printf("TRUTH_AB_017: MOVE11=%d MOVE12=%d%n", ta17, tb17);
        System.out.printf("TRUTH_AB_027: MOVE11=%d MOVE12=%d%n", ta27, tb27);

        int[] sweepRotsB = {0, 60, 120, 180, 240, 300};
        int bestComboDiff = Integer.MAX_VALUE;
        int bestComboRot = -1;
        boolean bestComboIsMove12 = false;
        SolverEngine.VisionOutput bestComboVo = null;
        for (int rot : sweepRotsB) {
            try {
                SolverEngine.VisionOutput v = SolverEngine.analyzeScreenshotArgb(px28, wh28[0], wh28[1], st2, 22, rot, bestCalibB, null, stages);
                int ta = countTruthDiffVs(v, t11);
                int tbv = countTruthDiffVs(v, t12);
                System.out.printf("ROT_AT_BESTCALIB rot=%d occupied=%d MOVE11=%d MOVE12=%d%n",
                        rot, countOccupied(v), ta, tbv);
                if (Math.min(ta, tbv) < bestComboDiff) {
                    bestComboDiff = Math.min(ta, tbv);
                    bestComboRot = rot;
                    bestComboIsMove12 = tbv < ta;
                    bestComboVo = v;
                }
            } catch (Throwable t) {
                System.out.printf("ROT_AT_BESTCALIB rot=%d occupied=-1 MOVE11=-1 MOVE12=-1%n", rot);
            }
        }
        try {
            SolverEngine.VisionOutput v28 = SolverEngine.analyzeScreenshotArgb(px28, wh28[0], wh28[1], st2, 22, 0, bestCalibB, null, stages);
            System.out.printf("TRUTH_AB_028: MOVE11=%d MOVE12=%d%n",
                    countTruthDiffVs(v28, t11), countTruthDiffVs(v28, t12));
        } catch (Throwable t) { /* metrics only */ }
        if (bestComboVo != null) {
            SolverEngine.CellState[] comboTruth = bestComboIsMove12 ? t12 : t11;
            System.out.printf("BEST_COMBO rot=%d truth=%s TRUTH_DIFF=%d%n",
                    bestComboRot, bestComboIsMove12 ? "MOVE12" : "MOVE11", bestComboDiff);
            for (int cid : ST2_CELLS) {
                String got = (bestComboVo.cells != null && cid < bestComboVo.cells.length && bestComboVo.cells[cid] != null)
                        ? fmtCell(bestComboVo.cells[cid].layers) : "empty";
                String exp = (cid < comboTruth.length && comboTruth[cid] != null) ? fmtCell(comboTruth[cid].layers) : "empty";
                if (!got.equals(exp)) {
                    System.out.printf("  BEST_COMBO_DIFF cell#%02d: got=[%s] exp=[%s]%n", cid, got, exp);
                }
            }
        }

        // STEP 8: training screens from session logs 232726/004231 (metrics only, no assertions)
        // truth boards t9..t15 / truthByMove are built at the top of main() via simulatePlaceCard
        java.io.File trainDir = new java.io.File("double_joy_android_apk/fixtures/stage2train");
        java.io.File[] trainFiles = trainDir.listFiles((d, n) -> n.toLowerCase().endsWith(".jpg"));
        if (trainFiles == null || trainFiles.length == 0) {
            System.out.println("TRAIN_ERROR: no files in double_joy_android_apk/fixtures/stage2train");
        } else {
            java.util.Arrays.sort(trainFiles);
            for (java.io.File tf : trainFiles) {
                try {
                    int[] whT = new int[2];
                    int[] pxT = loadArgb(tf.getPath(), whT);
                    String md5 = md5hex(tf);
                    SolverEngine.VisionOutput hdrT = SolverEngine.analyzeHeaderAndHandArgb(pxT, whT[0], whT[1], null, stages);
                    System.out.printf("TRAIN_HDR %s md5=%s size=%dx%d stage=%d score=%d target=%d%n",
                            tf.getName(), md5, whT[0], whT[1], hdrT.detectedStageNo, hdrT.detectedScore, hdrT.detectedTargetScore);
                    int move = parseMoveFromName(tf.getName());
                    if (move == -2) {
                        SolverEngine.VisionOutput pbCal = SolverEngine.analyzeScreenshotArgb(pxT, whT[0], whT[1], st2, 22, 0, bestCalibB, null, stages);
                        SolverEngine.VisionOutput pbRaw = SolverEngine.analyzeScreenshotArgb(pxT, whT[0], whT[1], st2, 22, 0, null, null, stages);
                        System.out.printf("TRAIN_PREBATTLE %s occupied=%d rawOccupied=%d (before battle, no truth)%n",
                                tf.getName(), countOccupied(pbCal), countOccupied(pbRaw));
                        continue;
                    }
                    SolverEngine.CellState[] truthM = (move > 0) ? truthByMove.get(move) : null;
                    int tdCal = -1, tdRaw = -1;
                    if (truthM != null) {
                        SolverEngine.VisionOutput cal = SolverEngine.analyzeScreenshotArgb(pxT, whT[0], whT[1], st2, 22, 0, bestCalibB, null, stages);
                        tdCal = countTruthDiffVs(cal, truthM);
                        SolverEngine.VisionOutput raw = SolverEngine.analyzeScreenshotArgb(pxT, whT[0], whT[1], st2, 22, 0, null, null, stages);
                        tdRaw = countTruthDiffVs(raw, truthM);
                        System.out.printf("TRAIN %s move=%d occupied=%d TRUTH_DIFF=%d RAW_TRUTH_DIFF=%d%n",
                                tf.getName(), move, countOccupied(cal), tdCal, tdRaw);
                    } else {
                        System.out.printf("TRAIN %s move=%d occupied=-1 TRUTH_DIFF=-1 RAW_TRUTH_DIFF=-1 (no truth for move)%n",
                                tf.getName(), move);
                    }
                } catch (Throwable t) {
                    System.out.printf("TRAIN_ERROR %s: %s %s%n", tf.getName(), t.getClass().getName(), t.getMessage());
                }
            }
        }

        // STEP 9: per-cell DETAIL tables at best calib + scale sensitivity on unique move9/move15 screens
        // (metrics only, no assertions)
        java.io.File detailFile9 = null, detailFile15 = null;
        java.io.File[] scanFiles = trainDir.listFiles((d, n) -> n.toLowerCase().endsWith(".jpg"));
        if (scanFiles != null) {
            for (java.io.File tf : scanFiles) {
                if (tf.getName().contains("004_232057")) detailFile9 = tf;
                if (tf.getName().contains("011_004145")) detailFile15 = tf;
            }
        }
        java.io.File[] detailFiles = {detailFile9, detailFile15};
        int[] detailMoves = {9, 15};
        double[] sensScs = {0.125, 0.132, 0.139};
        for (int di = 0; di < detailFiles.length; di++) {
            java.io.File df = detailFiles[di];
            if (df == null) {
                System.out.printf("DETAIL_ERROR move=%d: screen not found in stage2train%n", detailMoves[di]);
                continue;
            }
            try {
                int[] whD = new int[2];
                int[] pxD = loadArgb(df.getPath(), whD);
                SolverEngine.CellState[] truthM = truthByMove.get(detailMoves[di]);
                SolverEngine.VisionOutput voD = SolverEngine.analyzeScreenshotArgb(pxD, whD[0], whD[1], st2, 22, 0, bestCalibB, null, stages);
                for (int cid : ST2_CELLS) {
                    String got = (voD.cells != null && cid < voD.cells.length && voD.cells[cid] != null) ? fmtCell(voD.cells[cid].layers) : "empty";
                    String exp = (truthM != null && cid < truthM.length && truthM[cid] != null) ? fmtCell(truthM[cid].layers) : "empty";
                    String hs = (voD.measuredHeightSlices != null && cid < voD.measuredHeightSlices.length && voD.measuredHeightSlices[cid] > 0f)
                            ? String.format("%.1f", voD.measuredHeightSlices[cid]) : "-1";
                    System.out.printf("DETAIL %d cell#%02d got=[%s] exp=[%s] h=%s%n", detailMoves[di], cid, got, exp, hs);
                }
                for (double sc : sensScs) {
                    SolverEngine.Calibration calibS = new SolverEngine.Calibration();
                    calibS.centerX = 0.49;
                    calibS.centerY = 0.461;
                    calibS.scaleX = sc;
                    calibS.scaleY = sc * (640.0 / 1138.0) * 1.012;
                    SolverEngine.VisionOutput voS = SolverEngine.analyzeScreenshotArgb(pxD, whD[0], whD[1], st2, 22, 0, calibS, null, stages);
                    System.out.printf("SCALE_SENS %s sc=%.4f occupied=%d TRUTH_DIFF=%d%n",
                            df.getName(), sc, countOccupied(voS), countTruthDiffVs(voS, truthM));
                }
            } catch (Throwable t) {
                System.out.printf("DETAIL_ERROR move=%d: %s %s%n", detailMoves[di], t.getClass().getName(), t.getMessage());
            }
        }

        // SECTION S12: кадры 2026-12-29 (Этап3: 005 свежая доска+рука; 161411: 015-017 Этап2 середина боя).
        // Права: session.log 161544 #5 (слоты s1=5x1→8x5→4x3, s2 НЕ пусто (Дв.Play), s3=8x6→2x3; поле пусто+замок#16),
        // session.log 161411 #15/#17 (рука s1=5x2→8x7, s2=8x4→5x1→8x3→5x1, s3=5x1→8x8; поле 14 стопок при 45/180).
        try {
            int[] whS3 = new int[2];
            int[] pxS3 = loadArgb("double_joy_android_apk/fixtures/stage3_005.jpg", whS3);
            SolverEngine.VisionOutput hhS3 = SolverEngine.analyzeHeaderAndHandArgb(pxS3, whS3[0], whS3[1], null, stages);
            System.out.printf("S12_005_HEADER: stage=%d score=%d target=%d%n",
                    hhS3.detectedStageNo, hhS3.detectedScore, hhS3.detectedTargetScore);
            System.out.println("S12_005_ARG_SCORE_PASSED=0");
            for (int i = 1; i <= 3; i++) {
                List<SolverEngine.Layer> sl = hhS3.waits.get(i);
                System.out.println("S12_005_SLOT" + i + ": [" + (sl == null ? "null" : fmtCell(sl)) + "]");
            }
            SolverEngine.StageCfg st3 = stages.get(3);
            SolverEngine.VisionOutput bS3 = SolverEngine.analyzeScreenshotArgb(pxS3, whS3[0], whS3[1], st3, 0, 0, null, null, stages);
            System.out.println("S12_005_BOARD_DETECTED: score=" + bS3.detectedScore + " stage=" + bS3.detectedStageNo);
            SolverEngine.CellState[] direct = SolverEngine.createStageBoard(st3, 0);
            System.out.println("S12_005_DIRECT_C16: lockScore=" + direct[16].lockScore
                    + " cellsTotal=" + st3.cells.size());
            printBoardTable("S12_005_BOARD", bS3);
            java.util.List<Integer> occS3 = new java.util.ArrayList<>();
            for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                if (bS3.cells != null && bS3.cells[cid] != null && bS3.cells[cid].exist == 1
                        && !bS3.cells[cid].isEmptyPlaceable()) occS3.add(cid);
            }
            System.out.println("S12_005_OCCUPIED=" + occS3);
            if (bS3.cells != null && bS3.cells.length > 16 && bS3.cells[16] != null) {
                SolverEngine.CellState c16 = bS3.cells[16];
                System.out.println("S12_005_C16: lockScore=" + c16.lockScore
                        + " locked=" + c16.isLocked()
                        + " layers=[" + fmtCell(c16.layers) + "]");
            }
        } catch (Throwable t) {
            System.out.println("S12_005_ERROR: " + t);
        }
        try {
            int[] whE2 = new int[2];
            int[] pxE2 = loadArgb("double_joy_android_apk/fixtures/stage2_015_160323.jpg", whE2);
            SolverEngine.VisionOutput hhE2 = SolverEngine.analyzeHeaderAndHandArgb(pxE2, whE2[0], whE2[1], null, stages);
            System.out.printf("S12_E2_HEADER: stage=%d score=%d target=%d%n",
                    hhE2.detectedStageNo, hhE2.detectedScore, hhE2.detectedTargetScore);
            for (int i = 1; i <= 3; i++) {
                List<SolverEngine.Layer> sl = hhE2.waits.get(i);
                System.out.println("S12_E2_SLOT" + i + ": [" + (sl == null ? "null" : fmtCell(sl)) + "]");
            }
            SolverEngine.StageCfg st2b = stages.get(hhE2.detectedStageNo > 0 ? hhE2.detectedStageNo : 2);
            SolverEngine.VisionOutput bE2 = SolverEngine.analyzeScreenshotArgb(pxE2, whE2[0], whE2[1], st2b, 45, 0, null, null, stages);
            printBoardTable("S12_E2_BOARD", bE2);
            // правда из session.log #15/#17: 14 стопок
            SolverEngine.CellState[] truthE2 = SolverEngine.createStageBoard(st2b, 45);
            int[][] truthLayers = {
                {2, 5, 9, 6, 1}, {3, 8, 9}, {4, 8, 9}, {9, 5, 8, 8, 1, 5, 2, 6, 1},
                {10, 5, 1}, {12, 6, 1}, {15, 6, 2}, {16, 5, 3, 1, 1}, {23, 6, 3},
                {24, 5, 5, 3, 4, 8, 1}, {25, 6, 1}, {30, 6, 9}, {31, 5, 7, 8, 2}, {32, 8, 1}
            };
            for (int[] spec : truthLayers) {
                SolverEngine.CellState cs = truthE2[spec[0]];
                cs.layers.clear();
                for (int i = 1; i + 1 < spec.length; i += 2) cs.layers.add(new SolverEngine.Layer(spec[i], spec[i + 1]));
            }
            int truthDiffE2 = 0;
            StringBuilder diffSb = new StringBuilder();
            for (int cid = 1; cid <= SolverEngine.MAX_POS_COUNT; cid++) {
                String got = (bE2.cells != null && bE2.cells[cid] != null && bE2.cells[cid].exist == 1)
                        ? fmtCell(bE2.cells[cid].layers) : "empty";
                String exp = fmtCell(truthE2[cid].layers);
                if (!got.equals(exp)) {
                    truthDiffE2++;
                    diffSb.append(" #").append(cid).append("[got=").append(got).append(" exp=").append(exp).append("]");
                }
            }
            System.out.println("S12_E2_TRUTH_DIFF=" + truthDiffE2 + diffSb);
        } catch (Throwable t) {
            System.out.println("S12_E2_ERROR: " + t);
        }

        // SECTION S13: AR-маркеры против центров клеток (кадры 005/015-017). Метрика: BG_HITS —
        // сколько маркеров сели на фоновый пурпур вместо гекса (серый пустой/стопка/замок).
        try {
            String[] s13files = {
                    "double_joy_android_apk/fixtures/stage3_005.jpg",
                    "double_joy_android_apk/fixtures/stage2_015_160323.jpg"
            };
            int[] s13stages = {3, 2};
            int[] s13scores = {0, 45};
            for (int fi = 0; fi < s13files.length; fi++) {
                int[] whG = new int[2];
                int[] pxG = loadArgb(s13files[fi], whG);
                SolverEngine.VisionOutput voG = SolverEngine.analyzeScreenshotArgb(pxG, whG[0], whG[1],
                        stages.get(s13stages[fi]), s13scores[fi], 0, null, null, stages);
                SolverEngine.Calibration cal = voG.calibration;
                if (cal == null) { System.out.println("S13[" + fi + "]: no calibration"); continue; }
                SolverEngine.StageCfg cfgG = stages.get(s13stages[fi]);
                double mnX = 1e9, mxX = -1e9, mnY = 1e9, mxY = -1e9;
                for (SolverEngine.StageCellCfg sc : cfgG.cells) {
                    double[] wp = SolverEngine.cellWorldPos(sc.cellId, 0);
                    mnX = Math.min(mnX, wp[0]); mxX = Math.max(mxX, wp[0]);
                    mnY = Math.min(mnY, wp[1]); mxY = Math.max(mxY, wp[1]);
                }
                double midWx = 0.5 * (mnX + mxX), midWy = 0.5 * (mnY + mxY);
                int bgHits = 0;
                StringBuilder line = new StringBuilder();
                for (SolverEngine.StageCellCfg sc : cfgG.cells) {
                    double[] wp = SolverEngine.cellWorldPos(sc.cellId, 0);
                    float cx = (float) ((cal.centerX + ((wp[0] - midWx) / 100.0) * cal.scaleX) * whG[0]);
                    float cy = (float) ((cal.centerY + ((wp[1] - midWy) / 100.0) * cal.scaleY) * whG[1]);
                    int xi = Math.max(0, Math.min(whG[0] - 1, Math.round(cx)));
                    int yi = Math.max(0, Math.min(whG[1] - 1, Math.round(cy)));
                    int c = pxG[yi * whG[0] + xi];
                    int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                    int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                    int hCv, sCv, vCv = mx;
                    int d = mx - mn;
                    if (d == 0) { hCv = 0; sCv = 0; }
                    else {
                        sCv = (int) ((long) d * 255 / mx);
                        float hf;
                        if (mx == r) hf = ((float) (g - b)) / d + (g < b ? 6 : 0);
                        else if (mx == g) hf = ((float) (b - r)) / d + 2;
                        else hf = ((float) (r - g)) / d + 4;
                        hCv = Math.round(hf * 30);
                    }
                    boolean bg = (hCv >= 120 && hCv <= 140 && sCv >= 55 && sCv < 150 && vCv >= 135 && vCv <= 215);
                    if (bg) bgHits++;
                    if (line.length() > 0) line.append(' ');
                    line.append('#').append(sc.cellId).append(bg ? "BG" : "ok");
                }
                System.out.printf("S13[%d] %s cal=(cx=%.4f cy=%.4f sx=%.4f sy=%.4f) BG_HITS=%d/%d  %s%n",
                        fi, new java.io.File(s13files[fi]).getName(),
                        cal.centerX, cal.centerY, cal.scaleX, cal.scaleY, bgHits, cfgG.cells.size(), line);
            }
        } catch (Throwable t) {
            System.out.println("S13_ERROR: " + t);
        }

        // SECTION S14 (1.0.57 F8-F10): кадры боевой сессии 103508 — измерение панели бустеров,
        // слотов руки и занятости поля. Без ассертов: печатает значения для приёмки.
        String[] s14files = {
                "double_joy_android_apk/fixtures/s103508/f008-010.jpg",
                "double_joy_android_apk/fixtures/s103508/f076-077.jpg",
                "double_joy_android_apk/fixtures/s103508/f081-082.jpg"
        };
        for (String f14 : s14files) {
            try {
                int[] wh14 = new int[2];
                int[] px14 = loadArgb(f14, wh14);
                SolverEngine.VisionOutput h14 = SolverEngine.analyzeHeaderAndHandArgb(px14, wh14[0], wh14[1], null, stages);
                SolverEngine.TRAY_DEBUG = false;
                int stg14 = h14.detectedStageNo >= 1 ? h14.detectedStageNo : 3;
                SolverEngine.VisionOutput v14 = SolverEngine.analyzeScreenshotArgb(px14, wh14[0], wh14[1],
                        stages.get(stg14), Math.max(0, h14.detectedScore), 0, null, null, stages);
                String nm14 = new java.io.File(f14).getName();
                System.out.printf("S14 %s %dx%d: stage=%d score=%d target=%d%n", nm14, wh14[0], wh14[1],
                        h14.detectedStageNo, h14.detectedScore, h14.detectedTargetScore);
                // бустеры считает analyzeHeaderAndHandArgb (не analyzeScreenshotArgb)
                System.out.printf("S14 %s BOOSTERS hammer=%d move=%d refresh=%d%n", nm14,
                        h14.boostHammer, h14.boostMove, h14.boostRefresh);
                for (int i = 1; i <= 3; i++) {
                    List<SolverEngine.Layer> sl = h14.waits.get(i);
                    System.out.println("S14 " + nm14 + " SLOT" + i + ": [" + (sl == null ? "empty" : fmtCell(sl)) + "]");
                }
                StringBuilder occ14 = new StringBuilder();
                if (v14.cells != null) {
                    for (int cid = 1; cid < v14.cells.length; cid++) {
                        SolverEngine.CellState cs = v14.cells[cid];
                        if (cs != null && cs.exist == 1 && !cs.isEmptyPlaceable()) {
                            occ14.append(' ').append(cid).append('=').append(fmtCell(cs.layers));
                        }
                    }
                }
                System.out.println("S14 " + nm14 + " OCCUPIED:" + occ14);
            } catch (Throwable t) {
                System.out.println("S14_ERROR: " + t);
            }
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
        if (g28 != 0) fails.add("GREY_7_COUNT 028 expected 0, got " + g28 + " cells=" + g28Cells);
        // Решение владельца 2026-12-31: красная рамка (027) — редкость, игнорируем;
        // GREY_7 по 027 не проверяем (017/028 остаются строгими). Цифры TRUTH/GREY/fitSc — в аннотацию.
        String diag = "DIAG TRUTH_017=" + d17 + " TRUTH_027=" + d27 + " TRUTH_028=" + d28
                + " GREY_017=" + g17 + g17Cells + " GREY_027=" + g27 + g27Cells + " GREY_028=" + g28 + g28Cells
                + " fitSc17=" + b17.fitSc + " fitSc27=" + b27.fitSc + " fitSc28=" + b28.fitSc;
        if (!fails.isEmpty()) {
            for (String fmsg : fails) System.out.println("VISION_ASSERT_FAIL: " + fmsg);
            throw new AssertionError("VISION FAIL (" + fails.size() + " assertion(s)) " + diag);
        }
        System.out.println("VISION_TEST_PASS=1 " + diag);
        throw new AssertionError("DIAG_ONLY " + diag);
    }
}
