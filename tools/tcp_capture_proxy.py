#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
TCP-прокси для перехвата игрового трафика «Двойная радость» (raw TCP).

Игровой шлюз — puzzles-gate-glb.37games.com:8085 — сырое TCP, не TLS.
Прокси слушает локальный порт, пропускает все пакеты на настоящий сервер и
сохраняет raw-байты в two направления:

    capture/cap_<id>_c2s.bin   — клиент(игра) -> сервер
    capture/cap_<id>_s2c.bin   — сервер -> клиент(игра)
    capture/cap_<id>.log       — hexdump с метками времени/направления

Запуск (на ПК, где работает BlueStacks):
    python3 tcp_capture_proxy.py \
        --listen 0.0.0.0:8085 \
        --target puzzles-gate-glb.37games.com:8085 \
        --out capture

Тогда в эмуляторе нужно перенаправить puzzles-gate-glb.37games.com
в 10.0.2.2 (host ПК) через /etc/hosts — см. ГАЙД.
"""
import argparse
import os
import selectors
import socket
import sys
import time


def log(msg: str) -> None:
    print(msg, flush=True)


def hexline(data: bytes) -> str:
    h = data[:32].hex(' ')
    asc = ''.join(chr(b) if 32 <= b < 127 else '.' for b in data[:32])
    return f"{h} | {asc}"


def handle_conn(client: socket.socket, client_addr, target_addr, out_dir: str, conn_id: int) -> None:
    """Один клиент -> один upstream; bidirectional pump с сохранением."""
    c2s_path = os.path.join(out_dir, f"cap_{conn_id:03d}_c2s.bin")
    s2c_path = os.path.join(out_dir, f"cap_{conn_id:03d}_s2c.bin")
    log_path = os.path.join(out_dir, f"cap_{conn_id:03d}.log")
    c2s_f = open(c2s_path, 'wb')
    s2c_f = open(s2c_path, 'wb')
    log_f = open(log_path, 'w', encoding='utf-8')

    up = None
    try:
        up = socket.create_connection(target_addr, timeout=15)
        up.settimeout(None)
        client.settimeout(None)
        log(f"[{conn_id}] ✅ соединение {client_addr} -> {target_addr}")
        with open(log_path, 'a', encoding='utf-8') as lf:
            lf.write(f"=== conn {conn_id} {time.strftime('%Y-%m-%d %H:%M:%S')} {client_addr} -> {target_addr}\n")

        sel = selectors.DefaultSelector()
        sel.register(client, selectors.EVENT_READ, ('c2s', client, up, c2s_f))
        sel.register(up, selectors.EVENT_READ, ('s2c', up, client, s2c_f))

        while True:
            events = sel.select(timeout=60)
            if not events:
                # проверим, не закрылись ли сокеты
                if client.fileno() == -1 or up.fileno() == -1:
                    break
                continue
            for key, _ in events:
                direction, src, dst, dst_file = key.data
                try:
                    data = src.recv(65536)
                except (ConnectionResetError, OSError):
                    break
                if not data:
                    break
                dst_file.write(data)
                dst_file.flush()
                with open(log_path, 'a', encoding='utf-8') as lf:
                    lf.write(f"{time.strftime('%H:%M:%S')} [{direction}] {hexline(data)}\n")
                try:
                    dst.sendall(data)
                except (ConnectionResetError, OSError):
                    break
        sel.close()
    except Exception as e:
        log(f"[{conn_id}] ⚠ ошибка: {e}")
    finally:
        try:
            if up: up.close()
        except Exception:
            pass
        try:
            client.close()
        except Exception:
            pass
        try:
            c2s_f.close()
            s2c_f.close()
            log_f.close()
        except Exception:
            pass
        log(f"[{conn_id}] 🔚 соединение закрыто")


def main() -> None:
    ap = argparse.ArgumentParser(description="TCP-прокси-каптур для игрового шлюза")
    ap.add_argument("--listen", default="0.0.0.0:8085", help="локальный слушаемый адрес (host:port)")
    ap.add_argument("--target", default="puzzles-gate-glb.37games.com:8085", help="настоящий сервер (host:port)")
    ap.add_argument("--out", default="capture", help="папка для сохранения каптура")
    args = ap.parse_args()

    host, port = args.listen.rsplit(':', 1)
    target = tuple(args.target.rsplit(':', 1))
    os.makedirs(args.out, exist_ok=True)

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, int(port)))
    srv.listen(16)
    log(f"🎧 прокси слушает {host}:{port} -> {args.target}")
    log(f"💾 каптур в {args.out}/")
    log("⏳ ждём соединения игры из BlueStacks...")

    conn_id = 0
    try:
        while True:
            client, addr = srv.accept()
            conn_id += 1
            # обрабатываем в потоке — прокси остаётся в приёме
            import threading
            t = threading.Thread(target=handle_conn, args=(client, addr, target, args.out, conn_id), daemon=True)
            t.start()
    except KeyboardInterrupt:
        log("🛑 прокси остановлен")
    finally:
        srv.close()


if __name__ == "__main__":
    main()
