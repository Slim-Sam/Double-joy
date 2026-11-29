#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Служба скринов: принимает скриншоты игры, читает руки, сверяет с большой
таблицей переходов и возвращает отчёт.

Запуск: python3 server.py [порт]   (по умолчанию 8090, слушает 0.0.0.0)
"""
import json
import os
import sys
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from PIL import Image
import colorsys

BASE = os.path.dirname(os.path.abspath(__file__))
UPLOADS = os.path.join(BASE, "uploads")
RESULTS = os.path.join(BASE, "results")
os.makedirs(UPLOADS, exist_ok=True)
os.makedirs(RESULTS, exist_ok=True)

# --- палитра: hue -> id цвета (RU2ID из make_hand_transitions.py) -------------
# калибровано на скрине Эт.11 (розовый=Индейка×3/×4, оранжевый=Клён×5)
# (hue, окно, id, min_sat, max_light)
PALETTE = [
    (330, 30, 8, 0.50, 0.88),   # маджента -> Индейка
    (30, 12, 2, 0.55, 0.75),    # оранжевый -> Клён (узкое окно: тёплый фон игры)
]

# импорт логики сверки из репозитория
sys.path.insert(0, "/home/user/Double-joy/scripts")
try:
    from compare_server_hands import load_tables, hand_key as table_hand_key
    STAGE_T, GLOBAL_T = load_tables()
except Exception:
    STAGE_T, GLOBAL_T = {}, {}


def hue_of(r, g, b):
    h, l, s = colorsys.rgb_to_hls(r / 255, g / 255, b / 255)
    return h * 360, l, s


def parse_hands(path):
    """Скрин нормальной игры (руки внизу) -> dict с руками и статусом."""
    im = Image.open(path).convert("RGB")
    W, H = im.size
    px = im.load()
    # зона стопок (стопки y/H 0.685..0.765; сверху НЕ ниже0.667 — там тёплое
    # свечение фона-«мостик», снизу0.79 — до панели)
    y0, y1 = int(H * 0.667), int(H * 0.79)

    def cls(r, g, b):
        hd, l, s = hue_of(r, g, b)
        best, bestd = None, 999
        for ch, cw, cid, mins, maxl in PALETTE:
            lmin = 0.30 if cid == 2 else 0.25   # оранжевый: не давать фону-мостиком
            if s < mins or l < lmin or l > maxl:
                continue
            d = abs(hd - ch)
            d = min(d, 360 - d)
            if d <= cw and d < bestd:
                best, bestd = cid, d
        if best is None:
            return None
        return ("c", best)

    # собираем точки по классам
    from collections import defaultdict
    pts = defaultdict(list)
    for y in range(y0, y1, 2):
        for x in range(0, W, 2):
            c = cls(*px[x, y])
            if c:
                pts[c].append((x, y))

    # кластеры по X (стопки идут рядами, разрыв > 30px);
    # слишком широкий кластер (фон слился со стопкой) — дробим с разрывом 12px
    clusters = []
    for c, lst in pts.items():
        xs = sorted(set(x for x, _ in lst))
        if len(xs) < 60:
            continue

        def split(xs, gap):
            out = []
            start = prev = xs[0]
            for x in xs[1:]:
                if x - prev > gap:
                    out.append((start, prev))
                    start = x
                prev = x
            out.append((start, prev))
            return out

        parts = split(xs, 30)
        wide = []
        for a, b in parts:
            if b - a > W * 0.35:
                wide.extend(split([x for x in xs if a <= x <= b], 12))
            else:
                wide.append((a, b))
        for a, b in wide:
            clusters.append((c, a, b))
    # объединяем близкие по X кластеры одного цвета не надо — стопки разного цвета
    # фильтруем мусор: ширина40..35% экрана, не края экрана (фон-полосы)
    clusters = [c for c in clusters
                if 40 <= c[2] - c[1] <= W * 0.35 and c[1] > 5 and c[2] < W - 6]
    clusters.sort(key=lambda c: c[1])  # слева направо

    slots = []
    detail = []
    for c, xa, xb in clusters:
        # высота стопки в её колонке
        w = xb - xa + 1
        ys = []
        for y in range(y0, y1):
            cnt = 0
            for x in range(xa, xb + 1, 3):
                cc = cls(*px[x, y])
                if cc == c:
                    cnt += 1
            if cnt > (w // 3) * 0.5:
                ys.append(y)
        if not ys:
            continue
        h = max(ys) - min(ys) + 1
        if h < 40:
            continue  # мусор (чипы панели, блики)
        # формула калибровки (1080x2340): count = (h/w - 0.7375) / 0.0515
        cnt = round((h / w - 0.7375) / 0.0515)
        cnt = max(1, min(cnt, 9))
        cid = c[1] if c[0] == "c" else "?"
        hue = c[1] if c[0] == "?" else None
        detail.append({"color": cid, "hue": hue, "x": xa, "h": h, "w": w, "count": cnt})
        slots.append(f"{cid}_{cnt}|" if cid != "?" else f"?{hue}_{cnt}|")

    if len(slots) == 3:
        key = ",".join(sorted(slots))
        status = "ok" if all(not s.startswith("?") for s in slots) else "цвета не все калиброваны"
    else:
        key = None
        status = f"найдено стопок: {len(slots)} (нужно 3)"
    return {"size": [W, H], "slots": slots, "handKey": key, "status": status, "detail": detail}


def compare(hand_key_val, stage):
    """Сверка руки с таблицей: какая следующая рука ожидается и что говорил факт (если есть факт)."""
    if not hand_key_val:
        return None
    pred_s = None
    if stage:
        pred_s = STAGE_T.get((int(stage), hand_key_val))
    pred_g = GLOBAL_T.get(hand_key_val)
    return {
        "stage_pred": pred_s,
        "global_pred": pred_g,
        "in_stage": pred_s is not None,
        "in_global": pred_g is not None,
    }


PAGE = """<!DOCTYPE html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Служба скринов — руки с сервера</title>
<style>
 body{background:#12141c;color:#e8e6f0;font-family:Arial,sans-serif;margin:0;padding:16px}
 h1{font-size:20px;color:#ffd76a;margin:4px 0 2px}
 .sub{color:#9a97b5;font-size:13px;margin-bottom:14px}
 .card{background:#1b1e2b;border:1px solid #2c3044;border-radius:12px;padding:14px;margin-bottom:14px}
 input[type=file]{width:100%;padding:18px;border:2px dashed #4a4f6d;border-radius:10px;background:#141724;color:#cdc9e8}
 .ok{color:#5ad67d}.warn{color:#ffd76a}.err{color:#ff7a7a}
 table{border-collapse:collapse;width:100%;font-size:14px}
 td,th{border-bottom:1px solid #2c3044;padding:6px 8px;text-align:left}
 img{max-width:260px;border-radius:8px;margin:6px 6px 0 0;border:1px solid #2c3044}
 .row{display:flex;gap:14px;flex-wrap:wrap}
 .mono{font-family:monospace;color:#8fd7ff}
 .badge{display:inline-block;background:#262a3d;border-radius:6px;padding:2px 8px;font-size:12px}
</style></head><body>
<h1>📸 Служба скринов: руки → таблица</h1>
<div class="sub">Кидай скриншот игры (обычный экран с ручками или <b>режим наблюдения</b>) — служба прочтёт руки и сверит с большой таблицей переходов.</div>
<div class="card">
  <input type="file" id="f" accept="image/*">
  <div id="st" style="margin-top:10px"></div>
</div>
<div class="card" id="last" style="display:none"></div>
<div class="card"><b>📜 История</b><div id="hist" class="sub">пока пусто</div></div>
<script>
async function up(file){
  const st=document.getElementById('st');
  st.innerHTML='<span class="warn">отправляю…</span>';
  const r=await fetch('/upload?name='+encodeURIComponent(file.name),{method:'POST',body:file});
  const j=await r.json();
  show(j); load();
}
function show(j){
  const el=document.getElementById('last'); el.style.display='block';
  let h='<b>Результат</b><br>';
  if(j.error){el.innerHTML=h+'<span class="err">Ошибка: '+j.error+'</span>';return;}
  h+='<span class="badge">статус: '+j.parse.status+'</span> ';
  h+='<span class="badge">рука: <span class="mono">'+(j.parse.handKey||'—')+'</span></span><br>';
  if(j.image) h+='<img src="'+j.image+'">';
  if(j.cmp){
    h+='<table><tr><th>Что</th><th>Значение</th></tr>';
    h+='<tr><td>Этап</td><td>'+(j.stage||'?')+'</td></tr>';
    h+='<tr><td>Таблица (этап) ждёт</td><td class="mono">'+(j.cmp.stage_pred||'нет записи')+'</td></tr>';
    h+='<tr><td>Таблица (глобал) ждёт</td><td class="mono">'+(j.cmp.global_pred||'нет записи')+'</td></tr>';
    h+='</table>';
    if(!j.cmp.in_stage && !j.cmp.in_global) h+='<div class="warn">⚠ такой руки в таблице нет — это кандидат на пополнение</div>';
  }
  el.innerHTML=h;
}
async function load(){
  const r=await fetch('/api/list'); const j=await r.json();
  const el=document.getElementById('hist');
  if(!j.items.length){el.innerHTML='пока пусто';return;}
  el.innerHTML='<table><tr><th>время</th><th>файл</th><th>рука</th><th>статус</th></tr>'+
    j.items.map(i=>'<tr><td>'+i.time+'</td><td>'+i.name+'</td><td class="mono">'+(i.handKey||'—')+'</td><td>'+i.status+'</td></tr>').join('')+'</table>';
}
document.getElementById('f').onchange=e=>{ if(e.target.files[0]) up(e.target.files[0]); };
load();
</script></body></html>"""


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype="application/json; charset=utf-8"):
        data = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        path = self.path.split("?")[0]
        if path in ("/", "/index.html"):
            self._send(200, PAGE, "text/html; charset=utf-8")
        elif path == "/api/list":
            items = []
            for fn in sorted(os.listdir(RESULTS), reverse=True)[:50]:
                try:
                    d = json.load(open(os.path.join(RESULTS, fn), encoding="utf-8"))
                    items.append({"time": d["time"], "name": d["name"],
                                  "handKey": d.get("parse", {}).get("handKey"),
                                  "status": d.get("parse", {}).get("status")})
                except Exception:
                    pass
            self._send(200, json.dumps({"items": items}, ensure_ascii=False))
        elif path.startswith("/files/"):
            fn = os.path.basename(path)
            fp = os.path.join(UPLOADS, fn)
            if os.path.isfile(fp):
                ctype = "image/png" if fn.lower().endswith(".png") else "image/jpeg"
                self._send(200, open(fp, "rb").read(), ctype)
            else:
                self._send(404, b"{}")
        else:
            self._send(404, b"{}")

    def do_POST(self):
        if not self.path.startswith("/upload"):
            self._send(404, b"{}")
            return
        try:
            n = int(self.headers.get("Content-Length", 0))
            body = self.rfile.read(n)
            name = "shot.jpg"
            for part in self.path.split("?")[1:]:
                if part.startswith("name="):
                    name = part[5:]
            safe = "".join(ch for ch in os.path.basename(name) if ch.isalnum() or ch in "._-") or "shot.jpg"
            fn = f"{int(time.time())}_{safe}"
            fp = os.path.join(UPLOADS, fn)
            open(fp, "wb").write(body)
            res = {"time": time.strftime("%Y-%m-%d %H:%M:%S"), "name": name,
                   "image": f"/files/{fn}", "parse": {}, "cmp": None, "stage": None}
            try:
                res["parse"] = parse_hands(fp)
            except Exception as e:
                res["parse"] = {"status": f"ошибка разбора: {e}", "handKey": None}
            # этап подставит пользователь позже; пока без него — глобальная сверка
            res["cmp"] = compare(res["parse"].get("handKey"), res.get("stage"))
            json.dump(res, open(os.path.join(RESULTS, fn + ".json"), "w", encoding="utf-8"),
                      ensure_ascii=False, indent=1)
            self._send(200, json.dumps(res, ensure_ascii=False))
        except Exception:
            self._send(500, json.dumps({"error": traceback.format_exc(limit=3)}, ensure_ascii=False))


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8090
    srv = ThreadingHTTPServer(("0.0.0.0", port), H)
    print(f"Служба скринов: http://0.0.0.0:{port}  (uploads -> {UPLOADS})")
    srv.serve_forever()


if __name__ == "__main__":
    main()
