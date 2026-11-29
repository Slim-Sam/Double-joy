#!/usr/bin/env python3
"""Extract base.apk from a remote ZIP (APKMirror bundle) using HTTP Range."""
import struct, subprocess, sys, os, io, zlib

DL = ('https://www.apkmirror.com/wp-content/themes/APKMirror/download.php'
      '?id=17424047&key=d165d5206783a76e0876c8f5505ac77aa542d9c0')
UA = ('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 '
      '(KHTML, like Gecko) Version/17.4 Safari/605.1.15')
JAR = '/tmp/amck.txt'
OUTDIR = '/home/user/apk'
os.makedirs(OUTDIR, exist_ok=True)


def curl(args, out=None, timeout=60):
    cmd = ['curl', '-s', '--max-time', str(timeout), '-A', UA, '-c', JAR, '-b', JAR,
           '-L', '-w', '%{http_code}']
    if out:
        cmd += ['-o', out]
    cmd += args
    r = subprocess.run(cmd, capture_output=True)
    return r.stdout.decode().strip(), r.stderr


def resolve_location(url):
    """GET without following redirect; return Location header."""
    r = subprocess.run(['curl', '-s', '--max-time', '30', '-A', UA, '-c', JAR, '-b', JAR,
                        '-D', '-', '-o', '/dev/null', url], capture_output=True)
    hdr = r.stdout.decode('utf-8', 'replace')
    for line in hdr.splitlines():
        if line.lower().startswith('location:'):
            return line.split(':', 1)[1].strip()
    raise RuntimeError('no Location header:\n' + hdr[:500])


def ranged(url, start, end, timeout=120):
    """Return bytes for [start, end] inclusive."""
    r = subprocess.run(['curl', '-s', '--max-time', str(timeout), '-A', UA, '-c', JAR, '-b', JAR,
                        '-L', '-r', f'{start}-{end}', '-w', '\n%{http_code}', url],
                       capture_output=True)
    raw = r.stdout
    i = raw.rfind(b'\n')
    code = raw[i + 1:].decode().strip()
    data = raw[:i]
    if code not in ('200', '206'):
        raise RuntimeError(f'range {start}-{end} -> HTTP {code}')
    if code == '200' and len(data) > end - start + 1 + 1024:
        # server ignored range; trim (shouldn't happen for CDN)
        pass
    return data


def main():
    url = resolve_location(DL)
    print('resolved:', url[:120], '...')

    # content-length via ranged probe of last byte (HEAD → 403 on R2)
    probe = ranged(url, 0, 0, timeout=30)
    # ask server for total size via a2-byte range at0..1? use Content-Range from headers:
    r = subprocess.run(['curl', '-s', '--max-time', '30', '-A', UA, '-c', JAR, '-b', JAR,
                        '-r', '0-0', '-D', '-', '-o', '/dev/null', url], capture_output=True)
    hdr = r.stdout.decode('utf-8', 'replace')
    print(hdr[:600])
    clen = None
    for line in hdr.splitlines():
        if line.lower().startswith('content-range:'):
            clen = int(line.split('/')[-1].strip())
    accept_ranges = 'accept-ranges: bytes' in hdr.lower()
    print('content-length:', clen, 'accept-ranges:', accept_ranges)
    if not clen:
        sys.exit('no content-length; abort')

    tail_sz = min(131072, clen)
    tail = ranged(url, clen - tail_sz, clen - 1, timeout=60)
    # find EOCD
    e = tail.rfind(b'PK\x05\x06')
    if e < 0:
        sys.exit('EOCD not found in tail')
    (disk, cddisk, nthis, ntotal, cdsize, cdoff, clen2) = struct.unpack_from('<HHHHIIH', tail, e + 4)
    comment_len = struct.unpack_from('<H', tail, e + 20)[0]
    print(f'EOCD: entries={ntotal} cdsize={cdsize} cdoff={cdoff} comment={comment_len}')
    # zip64?
    if cdoff == 0xFFFFFFFF or cdsize == 0xFFFFFFFF or ntotal == 0xFFFF:
        z = tail.rfind(b'PK\x06\x06')
        zloc = tail.rfind(b'PK\x06\x07')
        if z >= 0:
            # zip64 EOCD
            size, ntot64, cdsize64 = struct.unpack_from('<QIQ', tail, z + 4)[0], \
                struct.unpack_from('<Q', tail, z + 32)[0], struct.unpack_from('<Q', tail, z + 40)[0]
            cdoff64 = struct.unpack_from('<Q', tail, z + 48)[0]
            ntotal, cdsize, cdoff = ntot64, cdsize64, cdoff64
            print(f'zip64: entries={ntotal} cdsize={cdsize} cdoff={cdoff}')
        elif zloc >= 0:
            # zip64 locator -> zip64 eocd may be beyond tail if tail too small; expand
            tail2 = ranged(url, clen - min(clen, 1048576), clen - 1, timeout=60)
            e2 = tail2.rfind(b'PK\x05\x06')
            z2 = tail2.rfind(b'PK\x06\x06')
            if z2 >= 0:
                ntotal = struct.unpack_from('<Q', tail2, z2 + 32)[0]
                cdsize = struct.unpack_from('<Q', tail2, z2 + 40)[0]
                cdoff = struct.unpack_from('<Q', tail2, z2 + 48)[0]
                print(f'zip64(loc): entries={ntotal} cdsize={cdsize} cdoff={cdoff}')
            else:
                sys.exit('zip64 eocd not found')

    cd = ranged(url, cdoff, cdoff + cdsize - 1, timeout=120)
    if len(cd) < cdsize:
        sys.exit(f'central dir short: {len(cd)} < {cdsize}')
    # parse central directory entries
    p = 0
    entries = []
    while p + 46 <= len(cd):
        if cd[p:p + 4] != b'PK\x01\x02':
            break
        (ver_made, ver_need, flags, method, mtime, mdate, crc, csize, usize,
         nlen, elen, clen3, disk, iattr, eattr, loff) = struct.unpack_from('<HHHHHHIIIHHHHHII', cd, p + 4)
        name = cd[p + 46:p + 46 + nlen].decode('utf-8', 'replace')
        entries.append(dict(name=name, method=method, csize=csize, usize=usize,
                            crc=crc, flags=flags, loff=loff, eoff=p + 46 + nlen + elen))
        p += 46 + nlen + elen + clen3
    print(f'parsed {len(entries)} entries')
    for en in entries:
        print(f"  {en['name']}  c={en['csize']} u={en['usize']} m={en['method']}")

    # pick base.apk (contains resources.arsc)
    apks = [e for e in entries if e['name'].lower().endswith('.apk')]
    if not apks:
        sys.exit('no .apk in bundle')
    target = next((e for e in apks if e['name'] == 'base.apk'), None) or apks[0]
    print('TARGET:', target['name'], target['usize'])

    # local header of target
    lh = ranged(url, target['loff'], target['loff'] + 29, timeout=30)
    if lh[:4] != b'PK\x03\x04':
        sys.exit('bad local header')
    nlen, elen = struct.unpack_from('<HH', lh, 26)
    data_start = target['loff'] + 30 + nlen + elen
    data_end = data_start + target['csize'] - 1
    print(f'data [{data_start}..{data_end}] ({target["csize"]} bytes)')

    out_path = os.path.join(OUTDIR, 'base.apk')
    # stream the range directly to file in chunks
    got = 0
    chunk = 4 * 1024 * 1024
    with open(out_path, 'wb') as f:
        pos = data_start
        while pos <= data_end:
            end = min(pos + chunk - 1, data_end)
            data = ranged(url, pos, end, timeout=180)
            f.write(data)
            got += len(data)
            pos = end + 1
            print(f'  {got}/{target["csize"]}', flush=True)
    print('downloaded', got, '->', out_path)

    # decompress if needed
    if target['method'] == 0:
        apk = open(out_path, 'rb').read()
    elif target['method'] == 8:
        with open(out_path, 'rb') as f:
            raw = f.read()
        d = zlib.decompressobj(-15)
        apk = d.decompress(raw) + d.flush()
        if len(apk) != target['usize']:
            print(f'WARN size {len(apk)} != {target["usize"]}')
        with open(out_path, 'wb') as f:
            f.write(apk)
    else:
        sys.exit(f'unsupported method {target["method"]}')
    import hashlib
    print('MD5:', hashlib.md5(apk).hexdigest(), 'expected 28125bf3917f1c6f9e3a7b6a0698b9f9')
    print('size:', len(apk))


if __name__ == '__main__':
    main()
