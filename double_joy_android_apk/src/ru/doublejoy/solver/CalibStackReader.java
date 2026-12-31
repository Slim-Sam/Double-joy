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

        // EXP: верх сегмента слишком далеко над гранью клетки — это высокая чужая стопка сзади, не своя
        if (cy - segTop > 0.5 * hexPx + 10.5 * pitchPx) {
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
}
