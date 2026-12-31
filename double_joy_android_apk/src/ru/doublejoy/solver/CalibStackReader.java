package ru.doublejoy.solver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 1.0.71 (D71-1): подсчёт фишек в стопке по колонке пикселей скана.
 * Построчный порт artifacts/calib2.py (analyse2 / stripLabFrac / cfracLab / runs / merge).
 * Только распознавание скана; solver-формулы и палитра не меняются.
 *
 * Метки пикселей: 1..8 — цвет фишки, EMPTY, BG (как 'empty'/'bg' в эталоне), NONE — нет.
 * layersTopFirst — слои сверху вниз, как mylayers эталона.
 * Округление — Math.rint (банковское, как round() в Python); mode — первый встреченный максимум
 * (как Counter.most_common(1)).
 */
final class CalibStackReader {

    static final int EMPTY = -1;
    static final int BG = -2;
    static final int NONE = -3;
    static final int LOCKED_GREY = 7;
    // SCANDBG (диагностика): строка на клетку в логе скана; на результат чтения не влияет
    static boolean SCANDBG_ON = true;

    static final class Read {
        int top = 0;                 // 0 = пусто, иначе цвет 1..8 (runs[0][0])
        boolean occluded = false;    // верх стопки слишком близко к центру: перекрыто фронтом
        boolean locked = false;      // короткая серая верхняя грань = замок
        final List<int[]> layersTopFirst = new ArrayList<>(); // {colour, count}
        int segH = 0;
        // SCANDBG: промежуточные значения (только присваивания, логику не меняют)
        int dSegTop = -1;
        double dCy = 0.0, dHex = 0.0, dPitch = 0.0;
        double dNTopRaw = Double.NaN;
        int dNTop = 0;
        int dAboveBot = 0;
        boolean dBottomOcc = false;
    }

    private static final int[] PROTO_LAB;
    private static final int[][] PROTO_RGB;

    static {
        List<Integer> labs = new ArrayList<>();
        List<int[]> rgbs = new ArrayList<>();
        int[][] ny = SolverEngine.NEWYEAR_PALETTE_RGB;
        for (int c = 1; c <= 8; c++) {
            labs.add(c); rgbs.add(ny[c]);
            labs.add(c); rgbs.add(shade(ny[c], 0.72));
            labs.add(c); rgbs.add(shade(ny[c], 0.85));
            labs.add(c); rgbs.add(shade(ny[c], 1.18));
        }
        labs.add(EMPTY); rgbs.add(new int[]{186, 181, 203});
        labs.add(BG);    rgbs.add(new int[]{140, 120, 200});
        PROTO_LAB = new int[labs.size()];
        PROTO_RGB = new int[labs.size()][];
        for (int i = 0; i < labs.size(); i++) {
            PROTO_LAB[i] = labs.get(i);
            PROTO_RGB[i] = rgbs.get(i);
        }
    }

    private static int[] shade(int[] c, double k) {
        int[] o = new int[3];
        for (int i = 0; i < 3; i++) {
            o[i] = (int) Math.max(0.0, Math.min(255.0, Math.rint(c[i] * k)));
        }
        return o;
    }

    /** nearest(): первый минимум по порядку прототипов эталона. */
    static int nearest(int c) {
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        int best = NONE;
        long bd = Long.MAX_VALUE;
        for (int i = 0; i < PROTO_LAB.length; i++) {
            long dr = r - PROTO_RGB[i][0];
            long dg = g - PROTO_RGB[i][1];
            long db = b - PROTO_RGB[i][2];
            long d = dr * dr + dg * dg + db * db;
            if (d < bd) {
                bd = d;
                best = PROTO_LAB[i];
            }
        }
        return best;
    }

    static boolean isInt(int lab) {
        return lab >= 1;
    }

    /** Counter.most_common(1)[0][0]: первый встреченный из максимальных; NONE если пусто. */
    private static int mostCommon(Map<Integer, Integer> cnt) {
        int best = NONE;
        int bc = -1;
        for (Map.Entry<Integer, Integer> e : cnt.entrySet()) {
            if (e.getValue() > bc) {
                bc = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    private static void inc(Map<Integer, Integer> cnt, int key) {
        Integer v = cnt.get(key);
        cnt.put(key, v == null ? 1 : v + 1);
    }

    /** median() эталона: для чётного n — целочисленное среднее (floor). */
    private static int median(int[] v) {
        Arrays.sort(v);
        int n = v.length;
        return (n % 2 == 1) ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
    }

    /** medAt(x, y, r=2): покомпонентная медиана окна, обрезанного границами кадра. */
    private static int medRgb(int[] px, int W, int H, int x, int y) {
        int n = 0;
        int[] rs = new int[25], gs = new int[25], bs = new int[25];
        for (int yy = Math.max(0, y - 2); yy < Math.min(H, y + 3); yy++) {
            for (int xx = Math.max(0, x - 2); xx < Math.min(W, x + 3); xx++) {
                int c = px[yy * W + xx];
                rs[n] = (c >> 16) & 0xFF;
                gs[n] = (c >> 8) & 0xFF;
                bs[n] = c & 0xFF;
                n++;
            }
        }
        int r = median(Arrays.copyOf(rs, n));
        int g = median(Arrays.copyOf(gs, n));
        int b = median(Arrays.copyOf(bs, n));
        return (r << 16) | (g << 8) | b;
    }

    /** stripLabFrac(cx, y): мода меток полосы (в labOut[0]) и доля цветных меток (возврат). */
    private static double stripLabFrac(int[] px, int W, double cx, double half, int y, int[] labOut) {
        int a = Math.max(0, (int) (cx - half));
        int b = Math.min(W, (int) (cx + half) + 1);
        LinkedHashMap<Integer, Integer> cnt = new LinkedHashMap<>();
        int n = 0, nInt = 0;
        for (int x = a; x < b; x++) {
            int l = nearest(px[y * W + x]);
            inc(cnt, l);
            n++;
            if (isInt(l)) nInt++;
        }
        if (n == 0) {
            labOut[0] = NONE;
            return 0.0;
        }
        labOut[0] = mostCommon(cnt);
        return (double) nInt / n;
    }

    /** cfracLab(y): доля цветных меток в ±6 px от центра; мода цветных либо BG. */
    private static double cfracLab(int[] px, int W, int cxi, int y, int[] modeOut) {
        int a = Math.max(0, cxi - 6);
        int b = Math.min(W, cxi + 7);
        LinkedHashMap<Integer, Integer> cnt = new LinkedHashMap<>();
        int n = 0, nInt = 0;
        for (int x = a; x < b; x++) {
            int l = nearest(px[y * W + x]);
            n++;
            if (isInt(l)) {
                nInt++;
                inc(cnt, l);
            }
        }
        if (n == 0) {
            modeOut[0] = BG;
            return 0.0;
        }
        modeOut[0] = (nInt > 0) ? mostCommon(cnt) : BG;
        return (double) nInt / n;
    }

    static Read read(int[] px, int W, int H, double cx, double cy, double sc, double sy, int aboveBottomColour) {
        return read(px, W, H, cx, cy, sc, sy, aboveBottomColour, false);
    }

    /** aboveLocked: клетка сверху — замок (низ неизвестен, цвет не сравниваем). */
    static Read read(int[] px, int W, int H, double cx, double cy, double sc, double sy, int aboveBottomColour, boolean aboveLocked) {
        Read out = new Read();
        final double rowPitch = sy;              // rowPitch эталона (sy уже = scaleY*H)
        final double scPx = sc;                  // scPx эталона (sc уже = scaleX*W)
        final double hexPx = 1.058 * rowPitch;   // HEXK
        final double pitchPx = 0.0749 * scPx;    // PITCHK
        final double half = 0.32 * scPx;         // STRIPK
        final int gapMax = Math.max(2, (int) Math.rint(0.04 * scPx)); // GAPK
        final double thrf = 0.30;                // THRF
        // cx, cy — пиксели; cxi = int(round(cx))
        final int cxi = (int) Math.rint(cx);
        out.dCy = cy; out.dHex = hexPx; out.dPitch = pitchPx; out.dAboveBot = aboveBottomColour;

        int y0 = Math.max(0, (int) (cy - 2.3 * rowPitch));
        int y1 = Math.min(H - 1, (int) (cy + 1.7 * rowPitch));
        int nP = y1 - y0 + 1;
        if (nP <= 0) {
            return out;
        }
        double[] pFr = new double[nP];
        int[] pLab = new int[nP];
        int[] lab1 = new int[1];
        for (int i = 0; i < nP; i++) {
            pFr[i] = stripLabFrac(px, W, cx, half, y0 + i, lab1);
            pLab[i] = lab1[0];
        }

        // Метка центра: мода 5x5-медиан по полосе ±0.30·hexPx (включая empty/bg)
        int b0 = Math.max(0, (int) (cy - 0.30 * hexPx));
        int b1 = Math.min(H - 1, (int) (cy + 0.30 * hexPx));
        LinkedHashMap<Integer, Integer> cyCnt = new LinkedHashMap<>();
        boolean cyIntAny = false;
        for (int y = b0; y <= b1; y++) {
            int l = nearest(medRgb(px, W, H, cxi, y));
            inc(cyCnt, l);
            if (isInt(l)) cyIntAny = true;
        }
        int centreMode = cyCnt.isEmpty() ? EMPTY : mostCommon(cyCnt);
        int centreColour = isInt(centreMode) ? centreMode : NONE; // centreColour эталона (None если не int)

        // cand: строки с долей >= THRF и |y-cy| <= 0.35·rowPitch; i0 — ближайшая к cy
        int i0 = -1;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < nP; i++) {
            double dy = Math.abs((y0 + i) - cy);
            if (pFr[i] >= thrf && dy <= 0.35 * rowPitch && dy < bestD) {
                bestD = dy;
                i0 = i;
            }
        }
        if (i0 < 0 || !cyIntAny) {
            return out; // seg None → empty
        }

        // Рост сегмента вверх и вниз с допуском gapMax
        int lastGood = i0;
        int lo = i0, gap = 0;
        while (lo > 0) {
            if (pFr[lo - 1] >= thrf) {
                lo--; lastGood = lo; gap = 0;
            } else {
                gap++;
                if (gap > gapMax) break;
                lo--;
            }
        }
        int lastGoodHi = i0;
        int hi = i0;
        gap = 0;
        while (hi < nP - 1) {
            if (pFr[hi + 1] >= thrf) {
                hi++; lastGoodHi = hi; gap = 0;
            } else {
                gap++;
                if (gap > gapMax) break;
                hi++;
            }
        }
        int segTop = y0 + lastGood;      // seg[0]
        int segBot = y0 + lastGoodHi;    // seg[1]

        // cf-кэш: доля и мода центральной колонки по строке (индекс — y - y0)
        double[] cfFr = new double[nP];
        int[] cfMode = new int[nP];
        boolean[] cfDone = new boolean[nP];

        // Срез стыка снизу: провал доли с обменом цвета
        boolean dipDown = false;
        int yy = (int) (cy + 0.35 * hexPx);
        while (yy < segBot) {
            if (cfAt(px, W, cxi, yy, y0, nP, cfFr, cfMode, cfDone) < 0.35) {
                int d0 = yy;
                while (yy < segBot && cfAt(px, W, cxi, yy, y0, nP, cfFr, cfMode, cfDone) < 0.35) yy++;
                int d1 = yy - 1;
                if (d1 - d0 + 1 >= 3) {
                    int ca = modeRange(px, W, cxi, Math.max(segTop, d0 - 3), d0, y0, nP, cfFr, cfMode, cfDone);
                    int cb = modeRange(px, W, cxi, d1 + 1, Math.min(segBot + 1, d1 + 4), y0, nP, cfFr, cfMode, cfDone);
                    if (isInt(ca) && isInt(cb) && ca != cb && (d0 - 1 - segTop + 1) >= 0.7 * hexPx) {
                        lastGoodHi = d0 - 1 - y0;
                        segBot = d0 - 1;
                        dipDown = true;
                    }
                    break;
                }
            } else {
                yy++;
            }
        }

        // Срез стыка сверху
        yy = segTop;
        int limT = (int) (cy - 0.35 * hexPx);
        while (yy <= limT) {
            if (cfAt(px, W, cxi, yy, y0, nP, cfFr, cfMode, cfDone) < 0.35) {
                int d0 = yy;
                while (yy <= limT && cfAt(px, W, cxi, yy, y0, nP, cfFr, cfMode, cfDone) < 0.35) yy++;
                int d1 = yy - 1;
                if (d1 - d0 + 1 >= 3) {
                    int ca = modeRange(px, W, cxi, Math.max(segTop, d0 - 3), d0, y0, nP, cfFr, cfMode, cfDone);
                    int cb = modeRange(px, W, cxi, d1 + 1, Math.min(segBot + 1, d1 + 4), y0, nP, cfFr, cfMode, cfDone);
                    if (isInt(ca) && isInt(cb) && ca != cb && (segBot - (d1 + 1) + 1) >= 0.7 * hexPx) {
                        lastGood = d1 + 1 - y0;
                        segTop = d1 + 1;
                    }
                    break;
                }
            } else {
                yy++;
            }
        }

        // Перекрытие фронтом: верх стопки слишком близко к центру
        if (cy - segTop < 0.35 * hexPx) {
            out.occluded = true;
            out.dSegTop = segTop;
            return out;
        }

        int segBotRaw = segBot;

        // Обрезка переросшего низа
        double limY = cy + 0.5 * hexPx + 1.5 * pitchPx;
        if (segBot > limY) {
            int idxLast = -1;
            for (int i = lastGood; i <= lastGoodHi; i++) {
                if (y0 + i <= limY) idxLast = i;
            }
            if (idxLast >= 0) {
                lastGoodHi = idxLast;
                segBot = y0 + lastGoodHi;
            }
        }

        // runs сверху вниз: непрерывные отрезки одного цвета (нецветные строки берут цвет предыдущего)
        List<int[]> raw = new ArrayList<>();
        for (int i = lastGood; i <= lastGoodHi; i++) {
            int y = y0 + i;
            int lab = pLab[i];
            if (!isInt(lab)) {
                if (raw.isEmpty()) continue;
                lab = raw.get(raw.size() - 1)[0];
            }
            if (!raw.isEmpty() && raw.get(raw.size() - 1)[0] == lab) {
                raw.get(raw.size() - 1)[2] = y;
            } else {
                raw.add(new int[]{lab, y, y});
            }
        }

        // Короткие runs (< 0.7 pitch, либо < 1.2 pitch между одинаковыми соседями) — в более длинного соседа
        List<int[]> merged = new ArrayList<>();
        for (int[] r : raw) merged.add(r.clone());
        boolean changed = true;
        while (changed && merged.size() > 1) {
            changed = false;
            for (int i = 0; i < merged.size(); i++) {
                int rh0 = merged.get(i)[2] - merged.get(i)[1] + 1;
                boolean shorty = rh0 < 0.7 * pitchPx
                        || (rh0 < 1.2 * pitchPx && i > 0 && i < merged.size() - 1
                        && merged.get(i - 1)[0] == merged.get(i + 1)[0]
                        && protoDist(merged.get(i)[0], merged.get(i - 1)[0]) < 130.0);
                if (shorty) {
                    int j;
                    if (i == 0) {
                        j = 1;
                    } else if (i == merged.size() - 1) {
                        j = i - 1;
                    } else {
                        j = (merged.get(i - 1)[2] - merged.get(i - 1)[1]) >= (merged.get(i + 1)[2] - merged.get(i + 1)[1])
                                ? i - 1 : i + 1;
                    }
                    int lo2 = Math.min(merged.get(i)[1], merged.get(j)[1]);
                    int hi2 = Math.max(merged.get(i)[2], merged.get(j)[2]);
                    int keep = merged.get(j)[0];
                    merged.set(j, new int[]{keep, lo2, hi2});
                    merged.remove(i);
                    changed = true;
                    break;
                }
            }
        }

        // Склейка соседних одинаковых runs
        List<int[]> mm = new ArrayList<>();
        for (int[] r : merged) {
            if (!mm.isEmpty() && mm.get(mm.size() - 1)[0] == r[0]) {
                mm.get(mm.size() - 1)[2] = r[2];
            } else {
                mm.add(new int[]{r[0], r[1], r[2]});
            }
        }
        merged = mm;

        // 1.0.72 (правка): верхний ран клетки-соседки сверху (цвет aboveBottomColour) — чужой, режем.
        boolean bottomOccluded = dipDown;
        if ((aboveBottomColour != 0 || aboveLocked) && merged.size() > 1) {
            int[] r0 = merged.get(0);
            double aboveBaseY = cy - rowPitch + 0.5 * hexPx;
            // SCANDBG-правка: ран целиком над границей соседа сверху; при замке сверху — любой цвет, кроме серого
            boolean colourHit = aboveBottomColour != 0 && r0[0] == aboveBottomColour;
            boolean lockedHit = aboveBottomColour == 0 && aboveLocked && r0[0] != LOCKED_GREY;
            if ((colourHit || lockedHit) && r0[2] <= aboveBaseY + 2
                    && (r0[2] - r0[1] + 1) <= 1.9 * hexPx) {
                segTop = merged.get(1)[1];
                merged.remove(0);
            }
        }
        // 1.0.72 (правка): низ, уходящий далеко под центр, — перекрыт фронтом: срезаем последний ран
        if (segBotRaw > cy + 0.5 * hexPx + 0.6 * hexPx) {
            bottomOccluded = true;
            if (merged.size() > 1) {
                int[] rl = merged.get(merged.size() - 1);
                int[] rp = merged.get(merged.size() - 2);
                if (rl[1] >= cy - 0.35 * hexPx
                        && (rp[2] - merged.get(0)[1] + 1) >= 0.6 * hexPx) {
                    merged.remove(merged.size() - 1);
                    segBot = merged.get(merged.size() - 1)[2];
                }
            }
        }

        // Срез короткого верхнего run чужого цвета (тени над верхом стопки)
        while (merged.size() > 1 && isInt(centreColour) && merged.get(0)[0] != centreColour
                && (merged.get(0)[2] - merged.get(0)[1] + 1) < 0.6 * hexPx) {
            segTop = merged.get(1)[1];
            merged.remove(0);
        }

        if (merged.isEmpty()) {
            return out;
        }

        // Замок: короткий серый верхний run
        int r0h = merged.get(0)[2] - merged.get(0)[1] + 1;
        if (merged.get(0)[0] == LOCKED_GREY && r0h < 0.7 * hexPx) {
            out.locked = true;
            return out;
        }

        // Гард 1.0.71 (после locked-проверки): серый (7) не считается фишкой.
        // Ведущий 7-ран выбрасываем, верх сегмента сдвигаем вниз на его высоту.
        while (merged.size() > 1 && merged.get(0)[0] == LOCKED_GREY) {
            segTop = merged.get(1)[1];
            merged.remove(0);
        }
        if (merged.size() == 1 && merged.get(0)[0] == LOCKED_GREY) {
            return out; // одни серые — пусто
        }
        // Внутренний/нижний 7-ран убираем, его высоту сливаем в предыдущий ран.
        for (int idx = merged.size() - 1; idx >= 1; idx--) {
            if (merged.get(idx)[0] == LOCKED_GREY) {
                merged.get(idx - 1)[2] = merged.get(idx)[2];
                merged.remove(idx);
            }
        }
        if (merged.isEmpty()) {
            return out;
        }
        // Склейка соседних одинаковых runs после гарда
        List<int[]> mg = new ArrayList<>();
        for (int[] r : merged) {
            if (!mg.isEmpty() && mg.get(mg.size() - 1)[0] == r[0]) {
                mg.get(mg.size() - 1)[2] = r[2];
            } else {
                mg.add(new int[]{r[0], r[1], r[2]});
            }
        }
        merged = mg;

        // Слои: верхний run = 1 + round(max(0, h - hex)/pitch); остальные = max(1, round(h/pitch))
        out.dSegTop = segTop;
        out.dBottomOcc = bottomOccluded;
        if (bottomOccluded) {
            // 1.0.72 (правка): стопка обрезана снизу фронтом — общий счёт по верхнему краю
            int nTop = 1 + (int) Math.rint(Math.max(0.0, (cy - segTop - 0.5 * hexPx) / pitchPx));
            out.dNTopRaw = 1 + Math.max(0.0, (cy - segTop - 0.5 * hexPx) / pitchPx);
            out.dNTop = nTop;
            if (merged.size() == 1 && (merged.get(0)[2] - merged.get(0)[1] + 1) >= hexPx + pitchPx) {
                // видимый ран покрывает грань и хотя бы один слой: счёт по рану (как в обычной ветке)
                int rh1 = merged.get(0)[2] - merged.get(0)[1] + 1;
                out.layersTopFirst.add(new int[]{merged.get(0)[0],
                        Math.max(1, 1 + (int) Math.rint(Math.max(0.0, (rh1 - hexPx) / pitchPx)))});
            } else if (merged.size() == 1) {
                out.layersTopFirst.add(new int[]{merged.get(0)[0], Math.max(1, nTop)});
            } else {
                int sumUpper = 0;
                for (int idx = 0; idx < merged.size() - 1; idx++) {
                    int[] r = merged.get(idx);
                    int rh = r[2] - r[1] + 1;
                    int k = (idx == 0) ? 1 + (int) Math.rint(Math.max(0.0, rh - hexPx) / pitchPx)
                            : Math.max(1, (int) Math.rint(rh / pitchPx));
                    out.layersTopFirst.add(new int[]{r[0], k});
                    sumUpper += k;
                }
                int[] rl = merged.get(merged.size() - 1);
                int kVis = Math.max(1, (int) Math.rint((rl[2] - rl[1] + 1) / pitchPx));
                int rem = nTop - sumUpper;
                int kLast = (rem <= kVis + 2) ? Math.max(rem, Math.max(kVis, 1)) : kVis;
                out.layersTopFirst.add(new int[]{rl[0], kLast});
            }
        } else {
            for (int idx = 0; idx < merged.size(); idx++) {
                int[] r = merged.get(idx);
                int rh = r[2] - r[1] + 1;
                int k;
                if (idx == 0) {
                    k = 1 + (int) Math.rint(Math.max(0.0, rh - hexPx) / pitchPx);
                } else {
                    k = Math.max(1, (int) Math.rint(rh / pitchPx));
                }
                out.layersTopFirst.add(new int[]{r[0], k});
            }
        }
        out.top = merged.get(0)[0];
        out.segH = segBot - segTop + 1;
        return out;
    }

    /** SCANDBG: одна строка на клетку (логируется в SolverEngine при скане/adopt/Сверке). */
    static String scanDbgLine(int cid, Read r, int W, int H) {
        String nraw = Double.isNaN(r.dNTopRaw) ? "-" : String.format(Locale.ROOT, "%.3f", r.dNTopRaw);
        return String.format(Locale.ROOT,
                "SCANDBG #%d color=%d segTop=%d cy=%.2f hexPx=%.2f pitchPx=%.2f nTopRaw=%s nTop=%d aboveBot=%d occ=%b bocc=%b raster=%dx%d",
                cid, r.top, r.dSegTop, r.dCy, r.dHex, r.dPitch, nraw, r.dNTop, r.dAboveBot, r.occluded, r.dBottomOcc, W, H);
    }

    /** protoDist эталона по BASEPROTO (= NEWYEAR_PALETTE_RGB): евклидово расстояние. */
    private static double protoDist(int a, int b) {
        if (!isInt(a) || !isInt(b)) return 9999;
        int[] pa = SolverEngine.NEWYEAR_PALETTE_RGB[a];
        int[] pb = SolverEngine.NEWYEAR_PALETTE_RGB[b];
        double s = 0.0;
        for (int i = 0; i < 3; i++) {
            double d = pa[i] - pb[i];
            s += d * d;
        }
        return Math.sqrt(s);
    }

    /** cf(y) с кэшем; для строк вне prof-окна считается напрямую. Возвращает долю. */
    private static double cfAt(int[] px, int W, int cxi, int y, int y0, int nP,
                               double[] fr, int[] mode, boolean[] done) {
        int k = y - y0;
        if (k >= 0 && k < nP) {
            if (!done[k]) {
                int[] m = new int[1];
                fr[k] = cfracLab(px, W, cxi, y, m);
                mode[k] = m[0];
                done[k] = true;
            }
            return fr[k];
        }
        int[] m = new int[1];
        return cfracLab(px, W, cxi, y, m);
    }

    private static int modeRange(int[] px, int W, int cxi, int from, int to, int y0, int nP,
                                 double[] fr, int[] mode, boolean[] done) {
        LinkedHashMap<Integer, Integer> cnt = new LinkedHashMap<>();
        for (int yy = from; yy < to; yy++) {
            int k = yy - y0;
            int m;
            if (k >= 0 && k < nP) {
                cfAt(px, W, cxi, yy, y0, nP, fr, mode, done);
                m = mode[k];
            } else {
                int[] mo = new int[1];
                cfracLab(px, W, cxi, yy, mo);
                m = mo[0];
            }
            inc(cnt, m);
        }
        return cnt.isEmpty() ? NONE : mostCommon(cnt);
    }

    // ================= 1.0.76: принятый внешний алгоритм чтения доски =================
    // Построчный порт artifacts/dubly-1071-inputs/newscan_prototype.py (171/175 на фото-GT 11 бандлов):
    // метки ближайшего прототипа на кадре ширины 540, клетки спереди назад с claimed[],
    // крышка — по внешнему кольцу + ширина + переход сверху, spine — по боковым полям c медианой 5.
    // Старый read() выше не меняется; в analyzeScreenshotArgb доску читает только readBoardExt.
    // Округление — Math.rint (банковское, как round() в Python); тай-брейк мод — первое появление.

    static final int EXT_EMPTY = 0;
    static final int EXT_LOCKED = 1;
    static final int EXT_STACK = 2;
    static final int EXT_OCCLUDED = 3; // центр клетки захвачен передней стопкой: результата нет

    private static final int LAB_NONE = -999;

    static final class ExtRead {
        int kind = EXT_EMPTY;
        final List<int[]> layersBottomFirst = new ArrayList<>(); // {colour,count} снизу вверх, как cs.layers
        double conf = 0.0; // STACK: score крышки; LOCKED: доля серого; EMPTY/OCC: 0
        int capLab = 0;
        int kcap = 0;
    }

    private static final class DiscRes {
        final int[] cnt = new int[11];   // индекс: метка + 2
        final int[] first = new int[11]; // порядок первого появления (тай-брейк most_common)
        int uncl = 0;
        int tot = 0;
    }

    private static final class ExtCtx {
        int W, H;
        int[] lab;       // -2..8
        byte[] claimed;
        double sc, pitch, capHalfH, capH, floorDy;
        int[] cellIds;
        double[] cxs, cys;
        double bx, by;   // текущая клетка
        int ci;          // индекс текущей клетки в cellIds
    }

    /** most_common(1) по DiscRes: максимум, тай-брейк — первое появление. chipOnly: только метки >= 1. */
    private static int modeOf(DiscRes d, boolean chipOnly) {
        int bestLab = LAB_NONE;
        int bestCnt = 0;
        int bestFirst = Integer.MAX_VALUE;
        for (int li = 0; li < 11; li++) {
            int lab = li - 2;
            if (chipOnly && lab < 1) continue;
            int cn = d.cnt[li];
            if (cn <= 0) continue;
            if (cn > bestCnt || (cn == bestCnt && d.first[li] < bestFirst)) {
                bestCnt = cn;
                bestFirst = d.first[li];
                bestLab = lab;
            }
        }
        return bestLab;
    }

    /** disc()/ring() эталона: ringMode — кольцо rIn..r (по умолчанию disc радиуса r). */
    private static DiscRes extDisc(ExtCtx c, double cx, double cy, double r, boolean ringMode, double rIn) {
        DiscRes d = new DiscRes();
        Arrays.fill(d.first, -1);
        double r2 = r * r;
        double rIn2 = rIn * rIn;
        int seq = 0;
        int y0 = (int) (cy - r), y1 = (int) (cy + r);
        int x0 = (int) (cx - r), x1 = (int) (cx + r);
        for (int yy = y0; yy <= y1; yy++) {
            if (yy < 0 || yy >= c.H) continue;
            int base = yy * c.W;
            double dy = yy - cy;
            double dy2 = dy * dy;
            for (int xx = x0; xx <= x1; xx++) {
                if (xx < 0 || xx >= c.W) continue;
                double dx = xx - cx;
                double d2 = dx * dx + dy2;
                if (ringMode) {
                    if (d2 < rIn2 || d2 > r2) continue;
                } else if (d2 > r2) {
                    continue;
                }
                d.tot++;
                int idx = base + xx;
                if (c.claimed[idx] != 0) continue;
                d.uncl++;
                int li = c.lab[idx] + 2;
                if (d.first[li] < 0) d.first[li] = seq++;
                d.cnt[li]++;
            }
        }
        return d;
    }

    /** strip_frac эталона: доля пикселей labArg среди незахваченных в полосе. */
    private static double extStripFrac(ExtCtx c, double cx, double y0, double y1, double half, int labArg) {
        int n = 0, hit = 0;
        int ya = (int) y0, yb = (int) y1;
        int xa = (int) (cx - half), xb = (int) (cx + half);
        for (int yy = ya; yy <= yb; yy++) {
            if (yy < 0 || yy >= c.H) continue;
            int base = yy * c.W;
            for (int xx = xa; xx <= xb; xx++) {
                if (xx < 0 || xx >= c.W) continue;
                int idx = base + xx;
                if (c.claimed[idx] != 0) continue;
                n++;
                if (c.lab[idx] == labArg) hit++;
            }
        }
        return n == 0 ? 0.0 : (double) hit / n;
    }

    /** row_width эталона: скан от краёв внутрь ±0.58*sc, 2 подряд пикселя labArg. */
    private static int extRowWidth(ExtCtx c, double bx, double y, int labArg) {
        int yi = (int) Math.rint(y);
        if (yi < 0 || yi >= c.H) return 0;
        int base = yi * c.W;
        int xLo = Math.max(0, (int) Math.rint(bx - 0.58 * c.sc));
        int xHi = Math.min(c.W - 1, (int) Math.rint(bx + 0.58 * c.sc));
        int xMidL = (int) Math.rint(bx - 0.22 * c.sc);
        int xMidR = (int) Math.rint(bx + 0.22 * c.sc);
        int left = -1;
        int leftLim = Math.min(xHi, xMidL);
        for (int xx = xLo; xx < leftLim; xx++) {
            if (c.claimed[base + xx] == 0 && c.lab[base + xx] == labArg
                    && c.claimed[base + xx + 1] == 0 && c.lab[base + xx + 1] == labArg) {
                left = xx;
                break;
            }
        }
        int right = -1;
        int rightLim = Math.max(xLo, xMidR);
        for (int xx = xHi; xx > rightLim; xx--) {
            if (c.claimed[base + xx] == 0 && c.lab[base + xx] == labArg
                    && c.claimed[base + xx - 1] == 0 && c.lab[base + xx - 1] == labArg) {
                right = xx;
                break;
            }
        }
        if (left < 0 || right < 0 || right <= left) return 0;
        return right - left + 1;
    }

    private static void extClaimDisc(ExtCtx c, double cx, double cy, double r) {
        double r2 = r * r;
        int y0 = (int) (cy - r), y1 = (int) (cy + r);
        int x0 = (int) (cx - r), x1 = (int) (cx + r);
        for (int yy = y0; yy <= y1; yy++) {
            if (yy < 0 || yy >= c.H) continue;
            int base = yy * c.W;
            double dy = yy - cy;
            double dy2 = dy * dy;
            for (int xx = x0; xx <= x1; xx++) {
                if (xx < 0 || xx >= c.W) continue;
                double dx = xx - cx;
                if (dx * dx + dy2 <= r2) c.claimed[base + xx] = 1;
            }
        }
    }

    private static void extClaimRect(ExtCtx c, double bx, double y0, double y1, double half) {
        int ya = (int) y0, yb = (int) y1;
        int xa = (int) (bx - half), xb = (int) (bx + half);
        for (int yy = ya; yy <= yb; yy++) {
            if (yy < 0 || yy >= c.H) continue;
            int base = yy * c.W;
            for (int xx = xa; xx <= xb; xx++) {
                if (xx < 0 || xx >= c.W) continue;
                c.claimed[base + xx] = 1;
            }
        }
    }

    /** base_solid_frac эталона: доля цветных между кандидатом крышки и полом клетки. */
    private static double extBaseSolidFrac(ExtCtx c, double bx, double by, int t) {
        if (t <= 2.0 * c.pitch) return 1.0;
        int n = 0, chip = 0;
        int y0 = (int) (by - t + 0.25 * c.sc);
        int y1 = (int) (by + 0.15 * c.sc);
        int half = (int) (0.18 * c.sc);
        int xa = (int) (bx - half), xb = (int) (bx + half);
        for (int yy = y0; yy <= y1; yy += 2) {
            if (yy < 0 || yy >= c.H) continue;
            int base = yy * c.W;
            for (int xx = xa; xx <= xb; xx += 2) {
                if (xx < 0 || xx >= c.W) continue;
                int idx = base + xx;
                if (c.claimed[idx] != 0) continue;
                n++;
                if (c.lab[idx] >= 1) chip++;
            }
        }
        return (double) chip / Math.max(1, n);
    }

    /** int_dom эталона: мода цветных в боковых полях строки yy, либо LAB_NONE. */
    private static int extIntDom(ExtCtx c, double bx, int yy) {
        if (yy < 0 || yy >= c.H) return LAB_NONE;
        int[] cnt = new int[11];
        int[] first = new int[11];
        Arrays.fill(first, -1);
        int uncl = 0;
        int seq = 0;
        int base = yy * c.W;
        int xa1 = (int) (bx - 0.30 * c.sc), xb1 = (int) (bx - 0.14 * c.sc);
        int xa2 = (int) (bx + 0.14 * c.sc), xb2 = (int) (bx + 0.30 * c.sc);
        for (int side = 0; side < 2; side++) {
            int xa = side == 0 ? xa1 : xa2;
            int xb = side == 0 ? xb1 : xb2;
            for (int xx = xa; xx <= xb; xx++) {
                if (xx < 0 || xx >= c.W) continue;
                int idx = base + xx;
                if (c.claimed[idx] != 0) continue;
                uncl++;
                int l = c.lab[idx];
                if (l >= 1) {
                    int li = l + 2;
                    if (first[li] < 0) first[li] = seq++;
                    cnt[li]++;
                }
            }
        }
        int tot = 0;
        for (int li = 3; li < 11; li++) tot += cnt[li]; // метки >= 1 -> li >= 3
        if (tot > 0 && tot >= 0.25 * Math.max(1, uncl)) {
            int bestLab = LAB_NONE, bestCnt = 0, bestFirst = Integer.MAX_VALUE;
            for (int li = 3; li < 11; li++) {
                if (cnt[li] <= 0) continue;
                if (cnt[li] > bestCnt || (cnt[li] == bestCnt && first[li] < bestFirst)) {
                    bestCnt = cnt[li];
                    bestFirst = first[li];
                    bestLab = li - 2;
                }
            }
            return bestLab;
        }
        return LAB_NONE;
    }

    /** cap_eval эталона: {score, t, lab, capCy, frac, width, trans} или null. */
    private static double[] extCapEval(ExtCtx c, int t) {
        double bx = c.bx, by = c.by;
        double capCy = by - t;
        double rej2 = (0.30 * c.sc) * (0.30 * c.sc);
        for (int j = 0; j < c.cellIds.length; j++) {
            if (j == c.ci) continue;
            double dx = c.cxs[j] - bx, dy = c.cys[j] - capCy;
            if (dx * dx + dy * dy < rej2) return null;
        }
        if (extBaseSolidFrac(c, bx, by, t) < 0.65) return null;
        DiscRes d = extDisc(c, bx, capCy, 0.38 * c.sc, true, 0.22 * c.sc);
        if (d.tot == 0 || d.uncl < 0.30 * d.tot) return null;
        int intTotal = 0;
        for (int li = 3; li < 11; li++) intTotal += d.cnt[li];
        if (intTotal == 0) return null;
        if (intTotal < 0.40 * d.uncl) return null;
        int lab = modeOf(d, true);
        int dom = d.cnt[lab + 2];
        double frac = (double) dom / intTotal;
        if (frac < 0.45) return null;
        // строгий гард против плоских серых замков, прочитанных как Круг (метка 7): cnt[-1] -> li=1
        if (lab == 7 && ((double) d.cnt[1] / Math.max(1, d.uncl) >= 0.20 || frac < 0.75)) return null;
        int w = extRowWidth(c, bx, capCy, lab);
        double wscore = 1.0 - Math.min(1.0, Math.abs(w - 1.02 * c.sc) / (0.40 * c.sc));
        double fIn = extStripFrac(c, bx, capCy - c.capHalfH + 3, capCy - c.capHalfH + 10, 0.30 * c.sc, lab);
        double fAbove = extStripFrac(c, bx, capCy - c.capHalfH - 10, capCy - c.capHalfH - 3, 0.30 * c.sc, lab);
        double trans = Math.max(0.0, Math.min(1.0, fIn - fAbove));
        if (lab == 7 && wscore < 0.15) return null;
        double s = 0.35 * frac + 0.35 * wscore + 0.30 * trans - 0.0002 * t;
        return new double[]{s, t, lab, capCy, frac, w, trans};
    }

    private static ExtRead extProcessCell(ExtCtx c, int ci, int unlock, int score) {
        ExtRead out = new ExtRead();
        double bx = c.cxs[ci], by = c.cys[ci];
        c.bx = bx;
        c.by = by;
        c.ci = ci;
        double sc = c.sc;

        // Конфиг-замок (unlock > score)
        if (unlock > score) {
            DiscRes d = extDisc(c, bx, by - 0.05 * sc, 0.40 * sc, false, 0);
            double greyfrac = (double) (d.cnt[9] + d.cnt[1]) / Math.max(1, d.uncl); // 7 -> li=9, -1 -> li=1
            out.kind = EXT_LOCKED;
            out.conf = greyfrac;
            extClaimDisc(c, bx, by, 0.45 * sc);
            return out;
        }

        // Визуальный замок (только если порог в конфиге вообще есть)
        if (unlock > 0) {
            DiscRes d = extDisc(c, bx, by, 0.28 * sc, false, 0);
            double g7 = (double) d.cnt[9] / Math.max(1, d.uncl);
            double em = (double) d.cnt[1] / Math.max(1, d.uncl);
            int otherN = 0;
            for (int li = 3; li < 11; li++) if (li != 9) otherN += d.cnt[li];
            double other = (double) otherN / Math.max(1, d.uncl);
            if (d.uncl >= 0.30 * d.tot && g7 >= 0.25 && em >= 0.25 && other < 0.15) {
                out.kind = EXT_LOCKED;
                out.conf = g7 + em;
                extClaimDisc(c, bx, by, 0.45 * sc);
                return out;
            }
        }

        // Пустая клетка по собственному центру
        {
            DiscRes d = extDisc(c, bx, by - 0.02 * sc, 0.28 * sc, false, 0);
            double empF = (double) d.cnt[1] / Math.max(1, d.uncl);
            int chipN = 0;
            for (int li = 3; li < 11; li++) chipN += d.cnt[li];
            double chipF = (double) chipN / Math.max(1, d.uncl);
            if (d.uncl < 0.15 * d.tot) {
                out.kind = EXT_OCCLUDED; // передней стопкой захвачено >= 85% диска
                return out;
            }
            if (empF >= 0.50 && chipF <= 0.25) {
                out.kind = EXT_EMPTY;
                extClaimDisc(c, bx, by, 0.42 * sc);
                return out;
            }
        }

        // Поиск крышки: шаг 2, затем уточнение ±3
        List<double[]> scores = new ArrayList<>();
        int t = 0;
        while (t <= 11.0 * c.pitch) {
            double[] r = extCapEval(c, t);
            if (r != null) scores.add(r);
            t += 2;
        }
        double[] best = null;
        if (!scores.isEmpty()) {
            List<double[]> pool = new ArrayList<>();
            for (double[] r : scores) if (r[6] >= 0.15) pool.add(r);
            if (pool.isEmpty()) pool = scores;
            double[] cand = pool.get(0);
            for (double[] r : pool) if (r[0] > cand[0]) cand = r;
            best = cand;
            int t0 = Math.max(0, (int) cand[1] - 3);
            int t1 = (int) cand[1] + 3;
            for (int tt = t0; tt <= t1; tt++) {
                double[] r = extCapEval(c, tt);
                if (r != null && r[0] > best[0]) best = r;
            }
        }
        if (best == null || best[0] < 0.50) {
            out.kind = EXT_EMPTY;
            return out;
        }
        double capCy = best[3];
        int caplab = (int) best[2];
        int tbest = (int) best[1];
        int kcap = Math.max(1, Math.min(12, 1 + (int) Math.rint(tbest / c.pitch)));
        out.capLab = caplab;
        out.kcap = kcap;
        out.conf = best[0];

        // Верх крышки: якорь capCy-capHalfH, уточнение в ±5px по int_dom
        double capTop = capCy - c.capHalfH;
        int minY = Math.max(0, (int) (capCy - c.capHalfH - 5));
        int maxY = (int) (capCy - c.capHalfH + 5);
        for (int yy = maxY; yy >= minY; yy--) {
            int l = extIntDom(c, bx, yy);
            if (l != caplab) {
                if (extIntDom(c, bx, yy - 1) != caplab && extIntDom(c, bx, yy - 2) != caplab) {
                    capTop = yy + 1;
                    break;
                }
            }
        }

        // Spine по боковым полям; верхняя грань крышки форсится в caplab
        List<Integer> rows = new ArrayList<>();
        int yend = (int) (by + c.floorDy + 3);
        int capFaceBot = (int) (capCy + c.capHalfH - 3);
        int xaL = (int) (bx - 0.28 * sc), xbL = (int) (bx - 0.12 * sc);
        int xaR = (int) (bx + 0.12 * sc), xbR = (int) (bx + 0.28 * sc);
        for (int y = (int) capTop; y <= yend && y >= 0 && y < c.H; y++) {
            if (y <= capFaceBot) {
                rows.add(caplab);
                continue;
            }
            int[] cnt = new int[11];
            int[] first = new int[11];
            Arrays.fill(first, -1);
            int uncl = 0, seq = 0;
            int base = y * c.W;
            for (int side = 0; side < 2; side++) {
                int xa = side == 0 ? xaL : xaR;
                int xb = side == 0 ? xbL : xbR;
                for (int xx = xa; xx <= xb; xx++) {
                    if (xx < 0 || xx >= c.W) continue;
                    int idx = base + xx;
                    if (c.claimed[idx] != 0) continue;
                    uncl++;
                    int l = c.lab[idx];
                    if (l >= 1) {
                        int li = l + 2;
                        if (first[li] < 0) first[li] = seq++;
                        cnt[li]++;
                    }
                }
            }
            int intn = 0;
            for (int li = 3; li < 11; li++) intn += cnt[li];
            if (intn > 0 && intn >= 0.25 * Math.max(1, uncl)) {
                int bestLab2 = LAB_NONE, bestCnt2 = 0, bestFirst2 = Integer.MAX_VALUE;
                for (int li = 3; li < 11; li++) {
                    if (cnt[li] <= 0) continue;
                    if (cnt[li] > bestCnt2 || (cnt[li] == bestCnt2 && first[li] < bestFirst2)) {
                        bestCnt2 = cnt[li];
                        bestFirst2 = first[li];
                        bestLab2 = li - 2;
                    }
                }
                rows.add(bestLab2);
            } else {
                rows.add(null);
            }
        }

        // Медиана по окну 5
        List<Integer> filt = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            int[] cnt = new int[11];
            int[] first = new int[11];
            Arrays.fill(first, -1);
            int seq = 0;
            int j0 = Math.max(0, i - 2), j1 = Math.min(rows.size(), i + 3);
            for (int j = j0; j < j1; j++) {
                Integer v = rows.get(j);
                if (v == null) continue;
                int li = v + 2;
                if (first[li] < 0) first[li] = seq++;
                cnt[li]++;
            }
            int bestLab3 = LAB_NONE, bestCnt3 = 0, bestFirst3 = Integer.MAX_VALUE;
            for (int li = 0; li < 11; li++) {
                if (cnt[li] <= 0) continue;
                if (cnt[li] > bestCnt3 || (cnt[li] == bestCnt3 && first[li] < bestFirst3)) {
                    bestCnt3 = cnt[li];
                    bestFirst3 = first[li];
                    bestLab3 = li - 2;
                }
            }
            filt.add(bestLab3 == LAB_NONE ? null : Integer.valueOf(bestLab3));
        }

        // Раны строк с допуском пустых <= 3
        List<int[]> runs = new ArrayList<>();
        int lastLab = 0;
        int gap = 0;
        for (int i = 0; i < filt.size(); i++) {
            Integer l = filt.get(i);
            if (l == null) {
                gap++;
                continue;
            }
            if (!runs.isEmpty() && lastLab == l.intValue() && gap <= 3) {
                runs.get(runs.size() - 1)[2] = i;
            } else {
                runs.add(new int[]{l.intValue(), i, i});
            }
            lastLab = l.intValue();
            gap = 0;
        }

        // Слияние коротких глитч-ранов — построчно как в эталоне
        boolean changed = true;
        while (changed && runs.size() > 1) {
            changed = false;
            for (int i = 0; i < runs.size(); i++) {
                int[] rn = runs.get(i);
                int rh = rn[2] - rn[1] + 1;
                if (i > 0 && i < runs.size() - 1 && rh < 2.2 * c.pitch
                        && runs.get(i - 1)[0] == runs.get(i + 1)[0]) {
                    runs.get(i - 1)[2] = runs.get(i + 1)[2];
                    runs.remove(i + 1);
                    runs.remove(i);
                    changed = true;
                    break;
                }
                if (rh < 0.6 * c.pitch) {
                    int j;
                    if (i == 0) {
                        j = 1;
                    } else if (i == runs.size() - 1) {
                        j = i - 1;
                    } else {
                        j = ((runs.get(i - 1)[2] - runs.get(i - 1)[1])
                                >= (runs.get(i + 1)[2] - runs.get(i + 1)[1])) ? i - 1 : i + 1;
                    }
                    runs.get(j)[1] = Math.min(runs.get(j)[1], rn[1]);
                    runs.get(j)[2] = Math.max(runs.get(j)[2], rn[2]);
                    runs.remove(i);
                    changed = true;
                    break;
                }
            }
        }

        if (runs.isEmpty()) {
            out.kind = EXT_EMPTY;
            return out;
        }
        if (runs.get(0)[0] != caplab) runs.get(0)[0] = caplab;

        // Высоты по длинам ранов: нижний ран слой считает от (rh - capH)
        List<int[]> layers = new ArrayList<>();
        for (int idx = 0; idx < runs.size(); idx++) {
            int[] rn = runs.get(idx);
            int rh = rn[2] - rn[1] + 1;
            int kk;
            if (idx == 0) {
                kk = 1 + (int) Math.rint(Math.max(0.0, (rh - c.capH) / c.pitch));
            } else {
                kk = Math.max(1, (int) Math.rint(rh / c.pitch));
            }
            layers.add(new int[]{rn[0], Math.max(1, kk)});
        }
        List<int[]> merged = new ArrayList<>();
        for (int[] l : layers) {
            if (!merged.isEmpty() && merged.get(merged.size() - 1)[0] == l[0]) {
                merged.get(merged.size() - 1)[1] += l[1];
            } else {
                merged.add(new int[]{l[0], l[1]});
            }
        }
        int lastIntRow = (int) capTop + runs.get(runs.size() - 1)[2];
        int formulaTotal = 0;
        for (int[] l : merged) formulaTotal += l[1];
        if (kcap - formulaTotal >= 2 && lastIntRow < by + c.floorDy - 10) {
            boolean allCap = true;
            for (int[] l : merged) if (l[0] != caplab) { allCap = false; break; }
            if (allCap) {
                merged.clear();
                merged.add(new int[]{caplab, kcap});
            } else {
                merged.get(0)[1] += (kcap - formulaTotal);
            }
        } else if (formulaTotal > kcap && merged.size() == 1 && merged.get(0)[0] == caplab) {
            // 1.0.79 fix: тень/фаска снизу раздувает rh на ~1 pitch; для одноцветной стопки
            // не даём формульной высоте превышать kcap (отчёт 180041: #2,#9,#10,#19 были kcap+1).
            merged.get(0)[1] = kcap;
        }
        out.kind = EXT_STACK;
        for (int i = merged.size() - 1; i >= 0; i--) { // merged — сверху вниз; cs.layers — снизу вверх
            int[] l = merged.get(i);
            out.layersBottomFirst.add(new int[]{l[0], l[1]});
        }
        extClaimRect(c, bx, capTop, by + c.floorDy, 0.46 * sc);
        return out;
    }

    /** PIL-BILINEAR-подобный ресемпл к ширине 540: треугольное ядро, опора расширяется при даунскейле. */
    private static int[] extResizeTo540(int[] px, int W, int H, int[] outWH) {
        int tw = 540;
        int th = Math.max(1, (int) Math.rint((double) H * tw / W));
        outWH[0] = tw;
        outWH[1] = th;
        if (W == tw && H == th) return px;
        float[] tmp = new float[tw * H * 3];
        double scaleX = (double) W / tw;
        double radX = Math.max(1.0, scaleX);
        for (int y = 0; y < H; y++) {
            int srcBase = y * W;
            int tmpBase = y * tw * 3;
            for (int x = 0; x < tw; x++) {
                double center = (x + 0.5) * scaleX - 0.5;
                int s0 = (int) Math.floor(center - radX);
                int s1 = (int) Math.ceil(center + radX);
                double sr = 0, sg = 0, sb = 0, sw = 0;
                for (int sx = s0; sx <= s1; sx++) {
                    if (sx < 0 || sx >= W) continue;
                    double wgt = 1.0 - Math.abs(sx - center) / radX;
                    if (wgt <= 0) continue;
                    int col = px[srcBase + sx];
                    sr += ((col >> 16) & 0xFF) * wgt;
                    sg += ((col >> 8) & 0xFF) * wgt;
                    sb += (col & 0xFF) * wgt;
                    sw += wgt;
                }
                int o = tmpBase + x * 3;
                tmp[o] = (float) (sr / sw);
                tmp[o + 1] = (float) (sg / sw);
                tmp[o + 2] = (float) (sb / sw);
            }
        }
        int[] out = new int[tw * th];
        double scaleY = (double) H / th;
        double radY = Math.max(1.0, scaleY);
        for (int y = 0; y < th; y++) {
            double center = (y + 0.5) * scaleY - 0.5;
            int s0 = (int) Math.floor(center - radY);
            int s1 = (int) Math.ceil(center + radY);
            for (int x = 0; x < tw; x++) {
                double sr = 0, sg = 0, sb = 0, sw = 0;
                for (int sy = s0; sy <= s1; sy++) {
                    if (sy < 0 || sy >= H) continue;
                    double wgt = 1.0 - Math.abs(sy - center) / radY;
                    if (wgt <= 0) continue;
                    int o = (sy * tw + x) * 3;
                    sr += tmp[o] * wgt;
                    sg += tmp[o + 1] * wgt;
                    sb += tmp[o + 2] * wgt;
                    sw += wgt;
                }
                int r = (int) Math.rint(sr / sw);
                int g = (int) Math.rint(sg / sw);
                int b = (int) Math.rint(sb / sw);
                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                out[y * tw + x] = (r << 16) | (g << 8) | b;
            }
        }
        return out;
    }

    /**
     * Чтение всей доски принятым внешним алгоритмом.
     * natBx/natBy — номинальные центры клеток в нативных пикселях кадра; scNative — масштаб камеры (px);
     * unlockScore[i] — unlockCellScore клетки; score — текущий счёт. Работа внутри — на ширине 540.
     */
    static Map<Integer, ExtRead> readBoardExt(int[] px, int W, int H,
            int[] cellIds, double[] natBx, double[] natBy, int[] unlockScore, int score, double scNative) {
        Map<Integer, ExtRead> results = new LinkedHashMap<>();
        int n = cellIds.length;
        if (n == 0) return results;
        double k = 540.0 / W;
        int[] wh = new int[2];
        int[] small = extResizeTo540(px, W, H, wh);
        int sw = wh[0], sh = wh[1];
        ExtCtx c = new ExtCtx();
        c.W = sw;
        c.H = sh;
        c.lab = new int[sw * sh];
        Map<Integer, Integer> cache = new LinkedHashMap<>();
        for (int i = 0; i < small.length; i++) {
            int rgb = small[i] & 0xFFFFFF;
            Integer v = cache.get(rgb);
            if (v == null) {
                v = Integer.valueOf(nearest(rgb));
                cache.put(Integer.valueOf(rgb), v);
            }
            c.lab[i] = v.intValue();
        }
        c.claimed = new byte[sw * sh];
        c.sc = scNative * k;
        c.pitch = 0.0749 * c.sc;
        c.capHalfH = 0.435 * c.sc;
        c.capH = 2.0 * c.capHalfH;
        c.floorDy = 0.432 * c.sc;
        c.cellIds = cellIds;
        c.cxs = new double[n];
        c.cys = new double[n];
        for (int i = 0; i < n; i++) {
            c.cxs[i] = natBx[i] * k;
            c.cys[i] = natBy[i] * k;
        }
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(c.cys[b.intValue()], c.cys[a.intValue()])); // спереди назад (cy убыв.)
        for (int oi = 0; oi < n; oi++) {
            int ci2 = order[oi].intValue();
            ExtRead r = extProcessCell(c, ci2, unlockScore[ci2], score);
            results.put(Integer.valueOf(cellIds[ci2]), r);
        }
        return results;
    }

    /** SCANDBG-строка внешнего ридера: kind/conf/крышка/слои снизу вверх. На результат не влияет. */
    static String extScanDbgLine(int cid, ExtRead r) {
        String kind = r == null ? "NONE"
                : r.kind == EXT_STACK ? "STACK"
                : r.kind == EXT_LOCKED ? "LOCKED"
                : r.kind == EXT_OCCLUDED ? "OCC" : "EMPTY";
        StringBuilder sb = new StringBuilder();
        sb.append("cid=").append(cid).append(" kind=").append(kind);
        if (r != null) {
            sb.append(String.format(Locale.US, " conf=%.2f cap=%d kcap=%d", r.conf, r.capLab, r.kcap));
            if (r.kind == EXT_STACK) {
                sb.append(" layers(b->t)=");
                for (int i = 0; i < r.layersBottomFirst.size(); i++) {
                    if (i > 0) sb.append(",");
                    int[] l = r.layersBottomFirst.get(i);
                    sb.append(l[0]).append("x").append(l[1]);
                }
            }
        }
        return sb.toString();
    }
}
