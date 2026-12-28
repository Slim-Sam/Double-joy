package ru.snowy.traptest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * Live decoder for the game gate stream (port 9929).
 * Cuts the byte stream into frames (magic 0x70A3 | f2 | nameLen | name |
 * bodyLen | body), counts idx per direction and decrypts bodies:
 *   p = ((c ^ X) - A) & 255, (X7, A7) from idx — see tools/traffic/DECRYPT_GUIDE.md.
 * ContinueResp bodies are gzip after decryption.
 */
public final class GateDecoder {
    private final Consumer<String> logger;
    private final ByteArrayOutputStream pendUp = new ByteArrayOutputStream();
    private final ByteArrayOutputStream pendDown = new ByteArrayOutputStream();
    private int idxUp;
    private int idxDown;
    private int loggedOtherUp;
    private int loggedOtherDown;
    private boolean resyncWarnedUp;
    private boolean resyncWarnedDown;

    // --- Авто-детектор орды на сервере 28 (пассивный парсинг живого трафика) ---
    // Срабатывает на PushSecretInfosS2C и на объектах карты WorldMapView*
    // (типы 9916/9917). Нужна только орда 5 уровня (20501) на сервере 28:
    // готовая сразу пишется как HORDE28 READY ..., созревающая — сначала
    // HORDE28 ... ready=false, а в момент финиша (по Ping) — HORDE28 READY.
    static volatile Consumer<String> hordeListener;
    private static final java.util.Set<Long> HORDE_TEMPLATES = new HashSet<Long>();
    static {
        HORDE_TEMPLATES.add(20101L);
        HORDE_TEMPLATES.add(20201L);
        HORDE_TEMPLATES.add(20301L);
        HORDE_TEMPLATES.add(20401L);
        HORDE_TEMPLATES.add(20501L);
        HORDE_TEMPLATES.add(10008L);
    }
    private static final Map<Long, String> seenHorde28 = new HashMap<Long, String>();
    private final java.util.Set<String> seenPacketNames = new java.util.HashSet<String>();
    private static final Map<Long, String> infoHorde28 = new HashMap<Long, String>();
    private static final Map<Long, Long> pendingHorde28 = new HashMap<Long, Long>();
    private static final Map<Long, String> pendingInfo28 = new HashMap<Long, String>();
    private static final Map<Long, Long> pendingOwner28 = new HashMap<Long, Long>();
    private static final Map<Long, Long> pendingWorld28 = new HashMap<Long, Long>();
    private static final Map<Long, long[]> pendingPos28 = new HashMap<Long, long[]>();
    static volatile long selfPlayerId;
    static volatile int lastViewX = -1;
    static volatile int lastViewY = -1;
    static volatile int lastViewZoom;
    static volatile int lastViewWorld;
    static volatile long lastViewF2val = 49;
    static volatile long lastViewF3val = 83;
    static volatile long lastInspectInst = -1;
    static volatile long readyHordeInst = -1;
    static volatile int readySeq;
    static volatile long lastViewAtMs;
    static volatile long readyX;
    static volatile long readyY;
    static volatile long readyWorld;
    static volatile long readyOwnerId;
    static volatile long lastGameMs;
    static volatile long lastGameWallMs;
    // Города игроков-состоящих-в-альянсе (объекты карты тип 1 с тегом/названием альянса)
    // по мирам: ключ world<<20|x<<10|y.
    // Собираются пассивно из любого кадра карты (zoom5 и zoom3 одинаково);
    // нужны фазе городов в TapSweep: секретки спавнятся у городов.
    private static final java.util.Set<Long> cityKeys =
            ConcurrentHashMap.newKeySet();

    // Игрок в каком-то альянсе? Признак — непустые тег (f6) и/или название
    // альянса (f7) в f4-подсообщении тип1-города. Поле f5 есть у всех городов
    // (почти у каждого уникально) — это не alliance id. Город без альянса
    // (Boredb со скриншота): f6/f7 отсутствуют. С альянсом (Sarkastra [Free]):
    // заполнены.
    private static boolean hasAlliance(List<Field> e) {
        for (Field f : e) {
            if (f.fn == 4 && f.wt == 2 && f.bytes != null) {
                List<Field> sf = parseFields(f.bytes);
                if (sf == null) return false;
                for (Field q : sf) {
                    if ((q.fn == 6 || q.fn == 7) && q.wt == 2
                            && q.bytes != null && q.bytes.length > 0) {
                        return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    private static void recordCity(long world, long x, long y) {
        if (world <= 0 || x < 0 || y < 0 || x > 1000 || y > 1000) return;
        cityKeys.add((world << 20) | (x << 10) | y);
    }

    static int knownCityCount(int world) {
        int n = 0;
        for (Long k : cityKeys) {
            if ((int) (k.longValue() >> 20) == world) n++;
        }
        return n;
    }

    static java.util.List<int[]> citiesOf(int world) {
        java.util.List<int[]> out = new ArrayList<int[]>();
        for (Long k : cityKeys) {
            long v = k.longValue();
            if ((int) (v >> 20) == world) {
                out.add(new int[]{(int) ((v >> 10) & 1023), (int) (v & 1023)});
            }
        }
        return out;
    }

    // --- Пассивный поиск готовой орды 5 уровня: ТОЛЬКО чтение трафика ---
    // Пакеты в поток игры не вставляются и не перешифровываются: сетевые
    // вставки (автоскан/автозабор пакетом) рвали соединение (-10013),
    // удалены в 0.30 по договорённости «только читаем».
    static volatile boolean passiveEnabled = true;
    static volatile int currentWorld;
    static volatile byte[] viewTemplatePlain;
    static volatile int viewTemplateHeaderF2;
    static volatile long viewTemplateZoom = 3;
    static volatile long viewTemplateF2val = 49;
    static volatile long viewTemplateF3val = 83;

    static int activeWorld() {
        int w = currentWorld;
        return w > 0 ? w : 28;
    }
    private static final SimpleDateFormat hordeTimeFmt =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    GateDecoder(Consumer<String> logger) {
        this.logger = logger;
    }

    void feed(String dir, byte[] buf, int off, int len) {
        ByteArrayOutputStream pend = "up".equals(dir) ? pendUp : pendDown;
        pend.write(buf, off, len);
        try {
            process(dir, pend);
        } catch (Throwable t) {
            logger.accept("GATE decode error [" + dir + "]: " + t.getMessage());
        }
    }

    private void process(String dir, ByteArrayOutputStream pend) {
        while (true) {
            byte[] all = pend.toByteArray();
            if (all.length < 10) return;
            if (all[0] != (byte) 0x70 || all[1] != (byte) 0xA3) {
                int found = -1;
                for (int i = 1; i + 1 < all.length; i++) {
                    if (all[i] == (byte) 0x70 && all[i + 1] == (byte) 0xA3) {
                        found = i;
                        break;
                    }
                }
                if (found < 0) {
                    // keep possible split magic tail
                    pend.reset();
                    if (all.length > 0) pend.write(all[all.length - 1]);
                    return;
                }
                boolean warned = "up".equals(dir) ? resyncWarnedUp : resyncWarnedDown;
                if (!warned) {
                    logger.accept("GATE resync [" + dir + "]: skipped " + found + " bytes");
                    if ("up".equals(dir)) resyncWarnedUp = true; else resyncWarnedDown = true;
                }
                pend.reset();
                pend.write(all, found, all.length - found);
                continue;
            }
            int nameLen = ((all[4] & 0xFF) << 8) | (all[5] & 0xFF);
            if (nameLen > 200) {
                // desync: drop magic and resync
                pend.reset();
                pend.write(all, 2, all.length - 2);
                continue;
            }
            int headerLen = 10 + nameLen;
            if (all.length < headerLen) return;
            long bodyLen = ((long) (all[6 + nameLen] & 0xFF) << 24)
                    | ((all[7 + nameLen] & 0xFFL) << 16)
                    | ((all[8 + nameLen] & 0xFFL) << 8)
                    | (all[9 + nameLen] & 0xFFL);
            if (bodyLen > 1_000_000) {
                pend.reset();
                pend.write(all, 2, all.length - 2);
                continue;
            }
            if (all.length < headerLen + bodyLen) return;
            int f2 = ((all[2] & 0xFF) << 8) | (all[3] & 0xFF);
            String name = new String(all, 6, nameLen, StandardCharsets.US_ASCII);
            byte[] body = new byte[(int) bodyLen];
            System.arraycopy(all, headerLen, body, 0, (int) bodyLen);
            int frameLen = headerLen + (int) bodyLen;
            pend.reset();
            if (all.length > frameLen) pend.write(all, frameLen, all.length - frameLen);

            int idx = "up".equals(dir) ? idxUp++ : idxDown++;
            handleFrame(dir, idx, name, f2, body);
        }
    }

    private void handleFrame(String dir, int idx, String name, int f2, byte[] body) {
        boolean mini = name.contains("MiniEliminate") || name.contains("PushMini");
        byte[] plain = body.length == 0 ? body : decodeBody(body, idx);
        if (!mini) {
            // v0.4: весь гейт-трафик — с полями (штурмы/ресурсы/герои живут не в мини-игре).
            if (plain == null && body.length > 0) {
                int shown = "up".equals(dir) ? loggedOtherUp : loggedOtherDown;
                if (shown < 20) {
                    logger.accept("GATE " + dir + " #" + idx + " " + name + " f2=" + f2
                            + " len=" + body.length + " DECODE-FAIL");
                    if ("up".equals(dir)) loggedOtherUp++; else loggedOtherDown++;
                }
            } else {
                if ("down".equals(dir) && plain != null
                        && "EyGameLoginRespS2C".equals(name)) {
                    Long pid = varintOf(parseFields(plain), 4);
                    if (pid != null) selfPlayerId = pid;
                }
                if ("up".equals(dir) && plain != null) {
                    if ("EnterWorldMapC2S".equals(name)) {
                        Long w = varintOf(parseFields(plain), 1);
                        if (w != null) currentWorld = w.intValue();
                    } else if ("LeaveWorldMapC2S".equals(name)) {
                        currentWorld = 0;
                    } else if ("WorldMapViewC2S".equals(name)) {
                        List<Field> vf = parseFields(plain);
                        Long z = varintOf(vf, 1);
                        if (z != null && z <= 3) {
                            viewTemplatePlain = plain.clone();
                            viewTemplateHeaderF2 = f2;
                            viewTemplateZoom = z;
                            Long a = varintOf(vf, 2);
                            if (a != null) viewTemplateF2val = a;
                            Long b = varintOf(vf, 3);
                            if (b != null) viewTemplateF3val = b;
                        }
                        if (vf != null) {
                            if (z != null) lastViewZoom = z.intValue();
                            Long a2 = varintOf(vf, 2);
                            if (a2 != null) lastViewF2val = a2;
                            Long b2 = varintOf(vf, 3);
                            if (b2 != null) lastViewF3val = b2;
                            for (Field f : vf) {
                                if (f.fn == 4 && f.wt == 2 && f.bytes != null) {
                                    List<Field> pf = parseFields(f.bytes);
                                    if (pf != null) {
                                        Long w = varintOf(pf, 1);
                                        Long x = varintOf(pf, 2);
                                        Long y = varintOf(pf, 3);
                                        // Координата 0 в protobuf опускается: отсутствующее поле = 0.
                                        if (w != null && (x != null || y != null)) {
                                            lastViewWorld = w.intValue();
                                            lastViewX = x == null ? 0 : x.intValue();
                                            lastViewY = y == null ? 0 : y.intValue();
                                            lastViewAtMs = System.currentTimeMillis();
                                        }
                                    }
                                }
                            }
                        }
                    } else if ("InspectSecretTaskC2S".equals(name)) {
                        Long ii = varintOf(parseFields(plain), 1);
                        if (ii != null) lastInspectInst = ii;
                    }
                }
                if ("Ping".equals(name)) {
                    Long gv = varintOf(parseFields(plain), 1);
                    if (gv != null) {
                        lastGameMs = gv;
                        lastGameWallMs = System.currentTimeMillis();
                        promoteReadyHordes();
                    }
                }
                if ("down".equals(dir) && plain != null
                        && "GainSecretTaskRewardS2C".equals(name)) {
                    Long gi = varintOf(parseFields(plain), 1);
                    Long gm = varintOf(parseFields(plain), 2);
                    logger.accept("GAIN-RESULT inst=" + gi + " mode=" + gm);
                }
                logger.accept("GATE " + dir + " #" + idx + " " + name + " f2=" + f2
                        + " len=" + body.length + " " + describeGeneric(plain));
                dumpFullHex(dir, idx, name, plain);
                dumpBoardCards(dir, idx, name, plain);
                dumpPathsOnce(dir, idx, name, plain);
            }
            return;
        }
        if (plain == null) {
            logger.accept("GATE " + dir + " #" + idx + " " + shortName(name) + " f2=" + f2
                    + " len=" + body.length + " DECODE-FAIL");
            return;
        }
        try {
            if (name.contains("ContinueResp") || name.contains("StartResp")) {
                logger.accept("GATE " + dir + " #" + idx + " " + shortName(name) + " len=" + body.length
                        + " -> " + describeBoard(plain));
            } else if (name.contains("SelectReq")) {
                List<Field> fs = parseFields(plain);
                logger.accept("GATE " + dir + " #" + idx + " SelectReq card="
                        + varintOf(fs, 2) + " f1=" + varintOf(fs, 1));
            } else if (name.contains("SelectResp")) {
                logger.accept("GATE " + dir + " #" + idx + " " + describeSelectResp(plain));
            } else if (name.contains("Quit")) {
                logger.accept("GATE " + dir + " #" + idx + " " + shortName(name)
                        + " fields=" + parseFields(plain));
            } else {
                logger.accept("GATE " + dir + " #" + idx + " " + shortName(name)
                        + " f2=" + f2 + " len=" + body.length + " " + describeGeneric(plain));
            }
            dumpFullHex(dir, idx, name, plain);
            dumpBoardCards(dir, idx, name, plain);
            dumpPathsOnce(dir, idx, name, plain);
        } catch (Throwable t) {
            logger.accept("GATE " + dir + " #" + idx + " " + shortName(name)
                    + " parse-error: " + t.getMessage());
        }
    }

    private String describeBoard(byte[] plain) throws IOException {
        byte[] raw = isGzip(plain) ? gunzip(plain) : plain;
        List<Field> top = parseFields(raw);
        if (top == null || top.isEmpty()) return "board parse failed hex=" + hexHead(raw, 96);
        List<Field> inner = boardInner(top);
        if (inner == null) return "board inner parse failed top=" + fieldsSummary(top, false)
                + " hex=" + hexHead(raw, 96);
        Map<Integer, Integer> floors = new TreeMap<Integer, Integer>();
        int hidden = 0;
        int count = 0;
        for (Field f : inner) {
            if (f.fn == 8 && f.wt == 2) {
                List<Field> e = parseFields(f.bytes);
                if (e == null) continue;
                count++;
                Long floor = varintOf(e, 6);
                Long suit = varintOf(e, 2);
                if (floor != null) {
                    int fl = floor.intValue();
                    floors.put(fl, floors.containsKey(fl) ? floors.get(fl) + 1 : 1);
                }
                if (suit == null) hidden++;
            }
        }
        return "raw " + raw.length + "B, board: " + count + " cards, hidden=" + hidden
                + ", floors=" + floors + ", innerNonF8=" + fieldsSummary(inner, true);
    }

    private static List<Field> boardInner(List<Field> top) {
        if (hasBoardCards(top)) return top;
        for (Field f : top) {
            if (f.wt != 2 || f.bytes == null) continue;
            List<Field> inner = parseFields(f.bytes);
            if (inner != null && hasBoardCards(inner)) return inner;
        }
        return null;
    }

    private static boolean hasBoardCards(List<Field> fs) {
        int n = 0;
        for (Field f : fs) if (f.fn == 8 && f.wt == 2) n++;
        return n >= 1;
    }

    private static String fieldsSummary(List<Field> fs, boolean skipF8) {
        return fieldsSummaryCapped(fs, skipF8, 60);
    }

    private static String fieldsSummaryCapped(List<Field> fs, boolean skipF8, int cap) {
        if (fs == null) return "null";
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        int shown = 0;
        for (Field f : fs) {
            if (skipF8 && f.fn == 8) continue;
            if (shown >= cap) {
                sb.append(", ..+").append(fs.size() - shown);
                break;
            }
            shown++;
            if (!first) sb.append(", ");
            first = false;
            sb.append('f').append(f.fn);
            if (f.wt == 0) {
                sb.append('=').append(f.val);
            } else if (f.wt == 2 && f.bytes != null) {
                sb.append(":len").append(f.bytes.length);
                String text = printableString(f.bytes);
                if (text != null) sb.append(" str='").append(text).append('\'');
                else {
                    String packed = packedVarints(f.bytes);
                    if (packed != null) sb.append(" packed=").append(packed);
                    else sb.append(" hex=").append(hexHead(f.bytes, 24));
                }
            } else {
                sb.append(":wt").append(f.wt);
            }
        }
        return sb.append(']').toString();
    }

    private static String printableString(byte[] b) {
        if (b.length == 0 || b.length > 128) return null;
        for (byte v : b) {
            int c = v & 0xFF;
            if (c < 32 || c > 126) return null;
        }
        return new String(b, StandardCharsets.US_ASCII);
    }

    private static String packedVarints(byte[] b) {
        if (b.length == 0 || b.length > 64) return null;
        List<String> vals = new ArrayList<String>();
        int[] pos = {0};
        while (pos[0] < b.length) {
            Long v = readVarint(b, pos);
            if (v == null) return null;
            vals.add(String.valueOf(v));
        }
        if (vals.isEmpty() || vals.size() > 16) return null;
        return vals.toString();
    }

    private static String hexHead(byte[] b, int maxBytes) {
        if (b == null) return "";
        int n = Math.min(b.length, maxBytes);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(String.format("%02x", b[i] & 0xFF));
        if (b.length > n) sb.append("..");
        return sb.toString();
    }

    private static String describeGeneric(byte[] plain) {
        if (plain == null) return "plain=null";
        byte[] raw = plain;
        boolean gz = isGzip(plain);
        if (gz) {
            try {
                raw = gunzip(plain);
            } catch (IOException e) {
                return "gzipFail hex=" + hexHead(plain, 192);
            }
        }
        List<Field> fs = parseFields(raw);
        if (fs == null) return "fields=unparseable gz=" + gz + " rawLen=" + raw.length
                + " hex=" + hexHead(raw, 192);
        return (gz ? "gzRaw=" + raw.length + " " : "") + "fields=" + fieldsSummary(fs, false)
                + " hex=" + hexHead(raw, 192);
    }

    // Полный hex распакованного тела пакетов с маршами/формацией: обычный summary
    // режет поля (60 шт. + hex 192B), а состав отрядов и герои нужны целиком.
    // CardMaster («Двойная радость»): пакеты маленькие (~250B), но generic-обрезка
    // на 192B срезала хвост очереди рук (f11) в PlaceResp/ViewResp — нужен полный hex.
    public interface CardMasterListener {
        void onPacket(String dir, String name, byte[] raw);
    }

    private static volatile CardMasterListener sCardMasterListener = null;

    public static void setCardMasterListener(CardMasterListener listener) {
        sCardMasterListener = listener;
    }

    private void dumpFullHex(String dir, int idx, String name, byte[] plain) {
        if (!name.contains("PlayerOwnedMarch") && !name.contains("FormationInfo")
                && !name.contains("EyGameLoginResp") && !name.contains("GetAllEquipment")
                && !name.contains("MiddleAgesLogin") && !name.contains("Building")
                && !name.contains("College") && !name.contains("CastleDevelopment")
                && !name.contains("SoldierShelter") && !name.contains("Tech")
                && !name.contains("Secret") && !name.contains("CorpseTide")
                && !name.contains("WorldMapView") && !name.contains("Mini")
                && !name.contains("CardMaster")
                && !name.contains("ContinueResp") && !name.contains("StartResp")
                && !name.contains("SelectResp")) return;
        byte[] raw = plain;
        if (isGzip(plain)) {
            try {
                raw = gunzip(plain);
            } catch (IOException e) {
                return;
            }
        }
        scanHorde28(dir, name, raw);
        CardMasterListener l = sCardMasterListener;
        if (l != null && name != null && name.contains("CardMaster")) {
            try { l.onPacket(dir, name, raw); } catch (Throwable ignored) {}
        }
        String hex = hexHead(raw, raw.length);
        int chunk = 6000;
        int parts = (hex.length() + chunk - 1) / chunk;
        for (int p = 0; p < parts; p++) {
            int from = p * chunk;
            int to = Math.min(hex.length(), from + chunk);
            logger.accept("FULLHEX " + dir + " #" + idx + " " + name
                    + " part=" + (p + 1) + "/" + parts + " rawLen=" + raw.length
                    + " hex=" + hex.substring(from, to));
        }
    }

    // Первый пакет каждого имени — полным деревом полей (PATHS/PF): так видна
    // структура любого пакета без знания его имени (например, whichever packet
    // грузит доску Шахты гномов). Повторы-подсообщения сворачиваются: ветка
    // раскрывается у первых двух, остальные — строкой "xN".
    private void dumpPathsOnce(String dir, int idx, String name, byte[] plain) {
        if (plain == null) return;
        String key = dir + " " + name;
        synchronized (seenPacketNames) {
            if (!seenPacketNames.add(key)) return;
        }
        try {
            byte[] raw = plain;
            boolean gz = isGzip(plain);
            if (gz) raw = gunzip(plain);
            List<Field> fs = parseFields(raw);
            logger.accept("PATHS " + dir + " #" + idx + " " + name + " gz=" + (gz ? 1 : 0)
                    + " rawLen=" + raw.length + (fs == null ? " unparseable" : ""));
            if (fs == null) return;
            int[] budget = {400};
            walkPaths(fs, "", 0, budget);
            logger.accept("PATHS-END " + dir + " " + name + " budgetLeft=" + budget[0]);
        } catch (Throwable ignored) {
        }
    }

    private void walkPaths(List<Field> fs, String prefix, int depth, int[] budget) {
        if (fs == null || budget[0] <= 0) return;
        Map<Integer, Integer> counts = new java.util.HashMap<Integer, Integer>();
        for (Field f : fs) counts.merge(f.fn, 1, Integer::sum);
        Map<Integer, Integer> shownMsg = new java.util.HashMap<Integer, Integer>();
        for (Field f : fs) {
            if (budget[0] <= 0) return;
            String path = prefix.isEmpty() ? "f" + f.fn : prefix + ".f" + f.fn;
            if (f.wt == 0) {
                emitPath(path + " = " + f.val, budget);
            } else if (f.wt == 1 || f.wt == 5) {
                emitPath(path + " fixed" + (f.wt == 1 ? 64 : 32) + "=0x" + hexHead(f.bytes, f.bytes.length), budget);
            } else if (f.wt == 2 && f.bytes != null) {
                String text = printableUtf8(f.bytes);
                List<Field> sub = (text == null && depth < 8 && f.bytes.length > 0) ? parseFields(f.bytes) : null;
                if (sub != null) {
                    int shown = shownMsg.containsKey(f.fn) ? shownMsg.get(f.fn) : 0;
                    if (shown < 2) {
                        shownMsg.put(f.fn, shown + 1);
                        emitPath(path + " {", budget);
                        walkPaths(sub, path, depth + 1, budget);
                        emitPath(path + " }", budget);
                    }
                    continue;
                }
                if (text != null) {
                    emitPath(path + " str=\"" + preview(text, 80) + "\" len=" + f.bytes.length, budget);
                } else {
                    String packed = packedVarintsWide(f.bytes);
                    if (packed != null) emitPath(path + " packed=" + packed + " len=" + f.bytes.length, budget);
                    else emitPath(path + " bytes len=" + f.bytes.length + " hex=" + hexHead(f.bytes, 48), budget);
                }
            }
        }
        for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
            int sh = shownMsg.containsKey(e.getKey()) ? shownMsg.get(e.getKey()) : 0;
            if (e.getValue() > sh && sh > 0) {
                String path = prefix.isEmpty() ? "f" + e.getKey() : prefix + ".f" + e.getKey();
                emitPath(path + " x" + e.getValue() + " (повторов всего, ветки показаны первые " + sh + ")", budget);
            }
        }
    }

    private void emitPath(String line, int[] budget) {
        if (budget[0] <= 0) return;
        budget[0]--;
        logger.accept("PF " + line);
    }

    private static String printableUtf8(byte[] b) {
        if (b.length == 0 || b.length > 512) return null;
        String str;
        try {
            java.nio.charset.CharsetDecoder dec = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            str = dec.decode(java.nio.ByteBuffer.wrap(b)).toString();
        } catch (Exception e) {
            return null;
        }
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            if (c < 0x20 || c == 0x7F) return null;
        }
        return str;
    }

    private static String preview(String str, int max) {
        return str.length() <= max ? str : str.substring(0, max) + "…";
    }

    private static String packedVarintsWide(byte[] b) {
        if (b.length == 0 || b.length > 256) return null;
        List<String> vals = new ArrayList<String>();
        int[] pos = {0};
        while (pos[0] < b.length) {
            Long v = readVarint(b, pos);
            if (v == null) return null;
            vals.add(String.valueOf(v));
            if (vals.size() > 40) return null;
        }
        return vals.toString();
    }

    // Полный разбор доски мини-игры (Шахта гномов и т.п.): все поля карточек f8
    // по отдельности — видно, что сервер присылает про скрытые ячейки, и все
    // прочие поля состояния (inner без f8 + верхнеуровневые поля, если доска вложена).
    private void dumpBoardCards(String dir, int idx, String name, byte[] plain) {
        if (plain == null) return;
        if (!name.contains("ContinueResp") && !name.contains("StartResp")) return;
        try {
            byte[] raw = isGzip(plain) ? gunzip(plain) : plain;
            List<Field> top = parseFields(raw);
            if (top == null || top.isEmpty()) return;
            List<Field> inner = boardInner(top);
            if (inner == null) return;
            logger.accept("BOARD " + dir + " #" + idx + " " + name + " rawLen=" + raw.length
                    + " innerFields=" + inner.size()
                    + " nonF8=" + fieldsSummaryCapped(inner, true, 200));
            if (inner != top) {
                logger.accept("BOARD top=" + fieldsSummaryCapped(top, false, 200));
            }
            int cardIdx = 0;
            for (Field f : inner) {
                if (f.fn == 8 && f.wt == 2 && f.bytes != null) {
                    List<Field> e = parseFields(f.bytes);
                    logger.accept("BOARD card#" + cardIdx + " "
                            + (e == null ? "unparseable len=" + f.bytes.length
                                    : fieldsSummaryCapped(e, false, 40)));
                    cardIdx++;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- детектор орды на сервере 28 ----

    private void scanHorde28(String dir, String name, byte[] raw) {
        if (!passiveEnabled) return;
        if (!"down".equals(dir) || raw == null) return;
        boolean push = name.contains("PushSecretInfos");
        boolean map = name.contains("WorldMapView");
        if (!push && !map) return;
        try {
            List<Field> top = parseFields(raw);
            if (top == null) return;
            if (push) {
                for (Field f : top) {
                    if (f.fn != 6 || f.wt != 2 || f.bytes == null) continue;
                    List<Field> e = parseFields(f.bytes);
                    if (e == null) continue;
                    Long tmpl = varintOf(e, 2);
                    if (tmpl == null || tmpl != 20501L) continue;
                    long[] pos = posOf(e);
                    if (pos == null || pos[0] != activeWorld()) continue;
                    boolean own = varintOf(e, 10) != null;
                    String nick = nickOf(e);
                    String owner = own ? "я" : (nick.isEmpty() ? "чужой" : nick);
                    long ownerId = own ? 0 : ownerIdOf(e);
                    reportHorde(varintOf(e, 1), tmpl, varintOf(e, 3),
                            pos[1], pos[2], pos[0], owner, ownerId, own, "PushSecret");
                }
            } else {
                for (Field f : top) {
                    if (f.fn != 5 || f.wt != 2 || f.bytes == null) continue;
                    List<Field> e = parseFields(f.bytes);
                    if (e == null) continue;
                    long[] pos = posOf(e);
                    if (pos == null || pos[0] != activeWorld()) continue;
                    List<Long> f1s = varintsOf(e, 1);
                    List<Long> f2s = varintsOf(e, 2);
                    List<Long> f3s = varintsOf(e, 3);
                    if (f3s.isEmpty()) continue;
                    long typ = f3s.get(0);
                    if (typ == 1) {
                        if (hasAlliance(e)) recordCity(pos[0], pos[1], pos[2]);
                        continue;
                    }
                    if (typ != 9916 && typ != 9917) continue;
                    if (f1s.size() < 2 || f2s.isEmpty()) continue;
                    Long tmpl = f2s.get(f2s.size() - 1);
                    if (tmpl != 20501L) continue;
                    Long fin = f3s.size() > 1 ? f3s.get(f3s.size() - 1) : null;
                    String nick = nickOf(e);
                    Long oid = varintOf(e, 5);
                    String owner = !nick.isEmpty() ? nick
                            : (oid != null ? "id" + oid : "?");
                    long ownerId = oid == null ? 0 : oid;
                    boolean own = selfPlayerId > 0 && ownerId == selfPlayerId;
                    reportHorde(f1s.get(f1s.size() - 1), tmpl, fin,
                            pos[1], pos[2], pos[0], owner, ownerId, own, "Map" + typ);
                }
            }
        } catch (Throwable t) {
            // Детектор не должен ронять декодер трафика.
        }
    }

    private static long[] posOf(List<Field> e) {
        for (Field f : e) {
            if (f.fn == 2 && f.wt == 2 && f.bytes != null) {
                List<Field> pf = parseFields(f.bytes);
                if (pf == null) continue;
                Long w = varintOf(pf, 1);
                Long x = varintOf(pf, 2);
                Long y = varintOf(pf, 3);
                if (w != null && (x != null || y != null)) {
                    return new long[]{w, x == null ? 0 : x, y == null ? 0 : y};
                }
            }
        }
        return null;
    }

    private static List<Long> varintsOf(List<Field> fs, int fn) {
        List<Long> out = new ArrayList<Long>();
        for (Field f : fs) {
            if (f.fn == fn && f.wt == 0) out.add(f.val);
        }
        return out;
    }

    private static long ownerIdOf(List<Field> e) {
        try {
            for (Field f : e) {
                if (f.fn != 6 || f.wt != 2 || f.bytes == null) continue;
                List<Field> owner = parseFields(f.bytes);
                if (owner == null) continue;
                for (Field of : owner) {
                    if (of.fn != 2 || of.wt != 2 || of.bytes == null) continue;
                    List<Field> player = parseFields(of.bytes);
                    if (player == null) continue;
                    Long id = varintOf(player, 1);
                    if (id != null) return id;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static String nickOf(List<Field> e) {
        try {
            for (Field f : e) {
                if (f.fn != 6 || f.wt != 2 || f.bytes == null) continue;
                List<Field> owner = parseFields(f.bytes);
                if (owner == null) continue;
                for (Field of : owner) {
                    if (of.fn != 2 || of.wt != 2 || of.bytes == null) continue;
                    List<Field> player = parseFields(of.bytes);
                    if (player == null) continue;
                    for (Field pf : player) {
                        if (pf.fn == 2 && pf.wt == 2 && pf.bytes != null) {
                            String nick = new String(pf.bytes, StandardCharsets.UTF_8);
                            StringBuilder clean = new StringBuilder();
                            for (int i = 0; i < nick.length() && clean.length() < 24; i++) {
                                char c = nick.charAt(i);
                                clean.append(c < 32 ? '?' : c);
                            }
                            if (clean.length() > 0) return clean.toString();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private void reportHorde(Long inst, long tmpl, Long fin,
                             long x, long y, long world, String owner,
                             long ownerId, boolean own, String src) {
        if (inst == null || tmpl != 20501L) return;
        synchronized (seenHorde28) {
            long nowWall = System.currentTimeMillis();
            long gameNow = lastGameMs > 0
                    ? lastGameMs + (nowWall - lastGameWallMs)
                    : nowWall;
            boolean ready = fin != null && fin <= gameNow;
            String finStr = "-";
            if (fin != null) {
                long devMs = nowWall + (fin - gameNow);
                finStr = hordeTimeFmt.format(new Date(devMs));
            }
            String base = "world=" + world + " tmpl=20501 inst=" + inst
                    + " pos=" + x + "," + y + " finish=" + finStr
                    + " owner=" + owner + " via=" + src;
            if (ready) {
                if (seenHorde28.containsKey(inst)) return;
                seenHorde28.put(inst, base);
                pendingHorde28.remove(inst);
                pendingInfo28.remove(inst);
                pendingOwner28.remove(inst);
                pendingWorld28.remove(inst);
                pendingPos28.remove(inst);
                readyHordeInst = inst; readySeq++;
                readyX = x;
                readyY = y;
                readyWorld = world;
                readyOwnerId = ownerId;
                emitHordeLine("HORDE" + world + " READY " + base + " ready=true");
            } else {
                if (seenHorde28.containsKey(inst)) return;
                if (fin != null) {
                    pendingHorde28.put(inst, fin);
                    pendingInfo28.put(inst, base);
                    pendingOwner28.put(inst, ownerId);
                    pendingWorld28.put(inst, world);
                    pendingPos28.put(inst, new long[]{x, y});
                }
                if (infoHorde28.containsKey(inst)) return;
                infoHorde28.put(inst, base);
                emitHordeLine("HORDE" + world + " " + base + " ready=false");
            }
        }
    }


    // Вызывается по каждому Ping: созревшая 20501 становится готовой,
    // даже если нового пакета с ней самой не приходило.
    private void promoteReadyHordes() {
        synchronized (seenHorde28) {
            if (!passiveEnabled || pendingHorde28.isEmpty() || lastGameMs <= 0) return;
            List<Long> readyInst = new ArrayList<Long>();
            for (Map.Entry<Long, Long> e : pendingHorde28.entrySet()) {
                if (e.getValue() <= lastGameMs) readyInst.add(e.getKey());
            }
            for (Long inst : readyInst) {
                String base = pendingInfo28.get(inst);
                Long ow = pendingOwner28.get(inst);
                Long wl = pendingWorld28.get(inst);
                long[] pp = pendingPos28.get(inst);
                pendingHorde28.remove(inst);
                pendingInfo28.remove(inst);
                pendingOwner28.remove(inst);
                pendingWorld28.remove(inst);
                pendingPos28.remove(inst);
                long w = wl == null ? activeWorld() : wl;
                if (base != null && !seenHorde28.containsKey(inst)) {
                    seenHorde28.put(inst, base);
                    readyHordeInst = inst; readySeq++;
                    readyX = pp == null ? 0 : pp[0];
                    readyY = pp == null ? 0 : pp[1];
                    readyWorld = w;
                    readyOwnerId = ow == null ? 0 : ow;
                    emitHordeLine("HORDE" + w + " READY " + base
                            + " ready=true via=PingTimer");
                }
            }
        }
    }

    private void emitHordeLine(String line) {
        logger.accept(line);
        Consumer<String> listener = hordeListener;
        if (listener != null) {
            try {
                listener.accept(line);
            } catch (Throwable ignored) {
            }
        }
    }

    private String describeSelectResp(byte[] plain) {
        List<Field> fs = parseFields(plain);
        if (fs == null || fs.isEmpty()) return "SelectResp parse failed";
        List<Field> inner = parseFields(fs.get(0).bytes);
        if (inner == null) return "SelectResp inner parse failed";
        Long move = varintOf(inner, 2);
        Long picked = varintOf(inner, 5);
        Long suit = varintOf(inner, 6);
        StringBuilder rev = new StringBuilder();
        int revCount = 0;
        for (Field f : inner) {
            if (f.fn == 10 && f.wt == 2) {
                List<Field> e = parseFields(f.bytes);
                Long id = varintOf(e, 1);
                Long s = varintOf(e, 2);
                if (revCount++ > 0) rev.append(", ");
                rev.append(id).append(":").append(s);
            }
        }
        return "SelectResp move=" + move + " picked=" + picked
                + (suit != null ? " burnedSuit=" + suit : "")
                + " reveals=[" + rev + "]";
    }

    // ---- cipher ----

    private static int rol8(int x) {
        x &= 255;
        return ((x << 4) | (x >> 4)) & 255;
    }

    private static byte[] decodeBody(byte[] body, int idx) {
        DecodeResult r = decodeBodyEx(body, idx);
        return r == null ? null : r.plain;
    }

    static final class DecodeResult {
        byte[] plain;
        int variant;
    }

    // variant 0 = X7, variant 1 = X7^128 (та же развилка, что в decodeBody).
    static DecodeResult decodeBodyEx(byte[] body, int idx) {
        int x7 = ((rol8(idx & 255) & 127) + 16) & 127;
        if ((idx & 15) == 15) x7 = (x7 + 1) & 127;
        if ((idx & 255) == 255) x7 = 0;
        int a7 = (126 - idx) & 127;
        int[] xs = {x7, x7 ^ 128};
        for (int vi = 0; vi < xs.length; vi++) {
            int X = xs[vi];
            byte[] p = new byte[body.length];
            for (int i = 0; i < body.length; i++) {
                p[i] = (byte) (((body[i] & 0xFF) ^ X) - a7);
            }
            if (isGzip(p) || protoValid(p)) {
                DecodeResult r = new DecodeResult();
                r.plain = p;
                r.variant = vi;
                return r;
            }
        }
        return null;
    }

    private static boolean isGzip(byte[] p) {
        return p.length >= 3 && p[0] == (byte) 0x1F && p[1] == (byte) 0x8B && p[2] == 8;
    }

    // ---- minimal protobuf ----

    static final class Field {
        int fn;
        int wt;
        long val;
        byte[] bytes;
    }

    private static Long readVarint(byte[] b, int[] pos) {
        long v = 0;
        int shift = 0;
        while (pos[0] < b.length && shift <= 63) {
            int byteVal = b[pos[0]++] & 0xFF;
            v |= (long) (byteVal & 0x7F) << shift;
            if ((byteVal & 0x80) == 0) return v;
            shift += 7;
        }
        return null;
    }

    static List<Field> parseFields(byte[] b) {
        List<Field> out = new ArrayList<Field>();
        int[] pos = {0};
        while (pos[0] < b.length) {
            Long tag = readVarint(b, pos);
            if (tag == null) return null;
            Field f = new Field();
            f.fn = (int) (tag >> 3);
            f.wt = (int) (tag & 7);
            if (f.fn <= 0 || f.fn > 2048) return null;
            if (f.wt == 0) {
                Long v = readVarint(b, pos);
                if (v == null) return null;
                f.val = v;
            } else if (f.wt == 2) {
                Long ln = readVarint(b, pos);
                if (ln == null || ln < 0 || ln > b.length - pos[0]) return null;
                f.bytes = new byte[ln.intValue()];
                System.arraycopy(b, pos[0], f.bytes, 0, ln.intValue());
                pos[0] += ln.intValue();
            } else if (f.wt == 1) {
                if (b.length - pos[0] < 8) return null;
                f.bytes = new byte[8];
                System.arraycopy(b, pos[0], f.bytes, 0, 8);
                pos[0] += 8;
            } else if (f.wt == 5) {
                if (b.length - pos[0] < 4) return null;
                f.bytes = new byte[4];
                System.arraycopy(b, pos[0], f.bytes, 0, 4);
                pos[0] += 4;
            } else {
                return null;
            }
            out.add(f);
        }
        return pos[0] == b.length ? out : null;
    }

    private static boolean protoValid(byte[] b) {
        return b.length > 0 && parseFields(b) != null;
    }

    private static Long varintOf(List<Field> fs, int fn) {
        if (fs == null) return null;
        for (Field f : fs) {
            if (f.fn == fn && f.wt == 0) return f.val;
        }
        return null;
    }

    private static byte[] gunzip(byte[] data) throws IOException {
        GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = gz.read(buf)) >= 0) out.write(buf, 0, n);
        gz.close();
        return out.toByteArray();
    }

    private static String shortName(String name) {
        String s = name;
        if (s.startsWith("MiniEliminateMaster")) s = s.substring("MiniEliminateMaster".length());
        if (s.startsWith("PushMiniEliminateMaster")) s = s.substring("PushMiniEliminateMaster".length());
        return s;
    }
}
