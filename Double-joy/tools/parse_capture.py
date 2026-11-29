#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Парсер каптура TCP-прокси (tcp_capture_proxy.py).

Анализирует raw-байты captura:
- размеры/hash каждого файла;
- hexdump (начало + конец);
- извлечение печатных строк с метками offset (можно увидеть
  читаемые имена/сообщения, если protobuf не шифрован);
- поиск произвольного подстроки (--find).

Запуск:
    python3 parse_capture.py capture
    python3 parse_capture.py capture --find CardMaster
    python3 parse_capture.py capture/cap_001_s2c.bin
"""
import argparse
import hashlib
import os
import re
import sys


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(65536), b''):
            h.update(chunk)
    return h.hexdigest()


def hexdump(data: bytes, width: int = 16) -> str:
    lines = []
    for off in range(0, len(data), width):
        chunk = data[off:off + width]
        hexpart = ' '.join(f'{b:02x}' for b in chunk)
        asc = ''.join(chr(b) if 32 <= b < 127 else '.' for b in chunk)
        lines.append(f'{off:08x}  {hexpart:<{width*3}}  {asc}')
    return '\n'.join(lines)


def extract_strings(data: bytes, minlen: int = 4) -> list:
    strs = []
    for m in re.finditer(rb'[\x20-\x7e]{%d,}' % minlen, data):
        s = m.group().decode('ascii', errors='replace')
        strs.append((m.start(), s))
    return strs


def analyze(path: str) -> None:
    size = os.path.getsize(path)
    print(f"\n{'='*70}")
    print(f"Файл: {path}  |  размер: {size} байт  |  sha256: {sha256(path)}")
    print(f"{'='*70}")
    with open(path, 'rb') as f:
        data = f.read()
    if not data:
        print("(пуст)")
        return

    print("\n--- hexdump (начало 256 байт) ---")
    print(hexdump(data[:256]))
    if len(data) > 256:
        print("\n--- hexdump (конец 128 байт) ---")
        print(hexdump(data[-128:]))

    strs = extract_strings(data)
    print(f"\n--- печатные строки: {len(strs)} ---")
    for off, s in strs[:60]:
        print(f"  +0x{off:04x}: {s}")
    if len(strs) > 60:
        print(f"  ... и ещё {len(strs)-60} строк (используйте --find для поиска)")


def main() -> None:
    ap = argparse.ArgumentParser(description="Парсер каптура игрового шлюза")
    ap.add_argument("path", help="папка capture или отдельный .bin/.log файл")
    ap.add_argument("--find", default=None, help="подстрока для поиска (печатная)")
    args = ap.parse_args()

    p = args.path
    if os.path.isdir(p):
        files = []
        for ext in ('.bin', '.log'):
            for name in sorted(os.listdir(p)):
                if name.endswith(ext):
                    files.append(os.path.join(p, name))
    else:
        files = [p]

    if not files:
        print("нет файлов каптура в", p)
        sys.exit(1)

    for f in files:
        analyze(f)

    if args.find:
        print(f"\n{'='*70}\nПОИСК: «{args.find}»\n{'='*70}")
        found = 0
        for f in files:
            with open(f, 'rb') as fh:
                data = fh.read()
            idx = 0
            needle = args.find.encode('utf-8', errors='ignore')
            while True:
                i = data.find(needle, idx)
                if i == -1:
                    break
                print(f"  {f}: +0x{i:04x}")
                found += 1
                idx = i + 1
                if found > 40:
                    print("  ...(ограничено)")
                    break
        if found == 0:
            print("  (не найдено — возможно, данные в бинармах/зашифрованы)")


if __name__ == "__main__":
    main()
