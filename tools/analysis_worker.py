#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Внешний анализатор «Двойная радость» (analysis_worker).

Цикл: git pull → analysis/req_*.json без resp → PlanSolver (Java) →
analysis/resp_<id>.json → git commit+push. APK (AnalysisChannel) опрашивает
resp через GitHub API и рисует AR-метки по полученному плану.

Запуск: python3 analysis_worker.py
"""
import base64
import json
import os
import subprocess
import sys
import time

REPO = "/home/user/Double-joy"
ANALYSIS_DIR = os.path.join(REPO, "analysis")
STAGES_CFG = os.path.join(REPO, "double_joy_android_apk", "assets", "stages_config.json")
SOLVER_DIR = "/tmp/djsolver"
JSON_JAR = os.path.join(REPO, "tools", "lib", "json.jar")
ANDROID_JAR = "/tmp/android_sdk/android-34/android.jar"
SOLVER_SRC = os.path.join(REPO, "tools", "PlanSolver.java")
SRC_PATH = os.path.join(REPO, "double_joy_android_apk/src")
LOG_PATH = "/home/user/analysis_worker.log"
POLL_SEC = 5

ENV = dict(os.environ)
ENV["GIT_SSH_COMMAND"] = (
    "ssh -i /home/user/double_joy_ssh_key -o StrictHostKeyChecking=no -o IdentitiesOnly=yes"
)
ENV["LANG"] = "C.UTF-8"


def log(msg: str) -> None:
    line = "[%s] %s" % (time.strftime("%H:%M:%S"), msg)
    print(line, flush=True)
    try:
        with open(LOG_PATH, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def git(*args: str, check: bool = True) -> subprocess.CompletedProcess:
    # identity передаётся явно — .git/config может не пережить перезагрузку песочницы.
    return subprocess.run(
        ["git", "-c", "user.name=Slim-Sam", "-c", "user.email=slimsamslim@gmail.com",
         *args], cwd=REPO, env=ENV,
        capture_output=True, text=True, timeout=120, check=check,
    )


def ensure_solver() -> None:
    cls = os.path.join(SOLVER_DIR, "ru/doublejoy/solver/PlanSolver.class")
    if os.path.exists(cls) and os.path.getmtime(cls) >= os.path.getmtime(SOLVER_SRC):
        return
    log("компиляция PlanSolver…")
    os.makedirs(SOLVER_DIR, exist_ok=True)
    r = subprocess.run(
        ["javac", "-encoding", "UTF-8", "-cp", ANDROID_JAR + ":" + JSON_JAR,
         "-sourcepath", SRC_PATH + ":" + os.path.join(REPO, "tools"),
         "-d", SOLVER_DIR, SOLVER_SRC],
        cwd=REPO, capture_output=True, text=True, timeout=300,
    )
    if r.returncode != 0:
        raise RuntimeError("javac failed: " + (r.stderr or r.stdout)[:2000])
    log("PlanSolver скомпилирован")


def convert_state(req: dict) -> dict:
    """req.state (формат buildCurrentSnapshotJson) → вход PlanSolver."""
    snap = req.get("state", {}) or {}
    cells = {}
    empty = 0
    for cid, c in (snap.get("cells") or {}).items():
        if not isinstance(c, dict) or c.get("exist") != 1:
            continue
        layers = c.get("layers") or []
        if layers:
            cells[str(cid)] = [[l.get("colour", 1), l.get("count", 1)] for l in layers]
        else:
            empty += 1
    waits = {}
    for sid, arr in (snap.get("waits") or {}).items():
        if arr:
            waits[str(sid)] = [[l.get("colour", 1), l.get("count", 1)] for l in arr]
    # Логика APK: при ≤5 пустых клетках считаем как survival, иначе deep.
    mode = "deep" if empty > 5 else "survival"
    return {
        "stage": snap.get("stageNo", -1),
        "score": snap.get("curScore", 0),
        "target": snap.get("targetScore", 600),
        "mode": mode,
        "cells": cells,
        "waits": waits,
    }


def solve(state: dict) -> dict:
    state_path = "/tmp/dj_analysis_state.json"
    with open(state_path, "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False)
    r = subprocess.run(
        ["java", "-Dfile.encoding=UTF-8", "-cp", SOLVER_DIR + ":" + JSON_JAR,
         "ru.doublejoy.solver.PlanSolver", state_path, STAGES_CFG, "--json"],
        capture_output=True, text=True, timeout=240,
    )
    out = (r.stdout or "").strip().splitlines()
    if r.returncode != 0 or not out:
        raise RuntimeError("PlanSolver failed: " + (r.stderr or "")[:500])
    return json.loads(out[-1])


def process_request(req_path: str) -> str:
    name = os.path.basename(req_path)
    req_id = name[:-5] if name.endswith(".json") else name  # req_...
    resp_path = os.path.join(ANALYSIS_DIR, "resp_%s.json" % req_id)
    with open(req_path, encoding="utf-8") as f:
        req = json.load(f)
    t0 = time.time()
    resp = solve(convert_state(req))
    resp["id"] = req.get("id", req_id)
    resp["ts"] = int(time.time() * 1000)
    with open(resp_path, "w", encoding="utf-8") as f:
        json.dump(resp, f, ensure_ascii=False)
    steps = len((resp.get("plan") or {}).get("steps") or [])
    note = resp.get("note", "")
    log("%s → status=%s steps=%d %.1fs %s" % (
        req_id, resp.get("status"), steps, time.time() - t0, note))
    return resp_path


def push_batch(new_files: list) -> None:
    if not new_files:
        return
    git("add", "--", *[os.path.relpath(p, REPO) for p in new_files])
    git("commit", "-m", "analysis: %d resp from worker" % len(new_files), check=False)
    for attempt in range(4):
        r = git("push", "origin", "master", check=False)
        if r.returncode == 0:
            log("push ok (%d resp)" % len(new_files))
            return
        log("push failed, pull+retry: " + (r.stderr or r.stdout).strip()[:200])
        time.sleep(2 + attempt * 2)
        git("pull", "--no-rebase", "origin", "master", check=False)
    log("PUSH FAILED after retries")


def main() -> None:
    log("analysis_worker старт (repo=%s)" % REPO)
    ensure_solver()
    os.makedirs(ANALYSIS_DIR, exist_ok=True)
    while True:
        try:
            os.makedirs(ANALYSIS_DIR, exist_ok=True)
            r = git("pull", "--no-rebase", "origin", "master", check=False)
            if r.returncode != 0:
                log("pull: " + (r.stderr or r.stdout).strip()[:200])
            new_files = []
            for name in sorted(os.listdir(ANALYSIS_DIR)):
                if not name.startswith("req_") or not name.endswith(".json"):
                    continue
                req_id = name[:-5]
                resp_name = "resp_%s.json" % req_id
                if os.path.exists(os.path.join(ANALYSIS_DIR, resp_name)):
                    continue
                try:
                    new_files.append(process_request(os.path.join(ANALYSIS_DIR, name)))
                except Exception as e:
                    log("ошибка %s: %s" % (req_id, e))
                    try:
                        fail = {"id": req_id, "ts": int(time.time() * 1000),
                                "status": "fail", "note": str(e)[:300]}
                        p = os.path.join(ANALYSIS_DIR, resp_name)
                        with open(p, "w", encoding="utf-8") as f:
                            json.dump(fail, f, ensure_ascii=False)
                        new_files.append(p)
                    except Exception:
                        pass
            if new_files:
                push_batch(new_files)
        except Exception as e:
            log("цикл: %s" % e)
        time.sleep(POLL_SEC)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(0)
