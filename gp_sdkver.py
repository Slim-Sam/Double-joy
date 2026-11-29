#!/usr/bin/env python3
"""gpassport dirLogin probe: sdkVersion=26111 / sdkVersionName=26.11.1_beta_c2fedc."""
import hashlib, time, urllib.request, urllib.parse, json, sys

HOST = 'https://gpassport.37games.com'
SEC = 'xdgslg@37global.com'
GAMECODE = 'xdgslg'
GAMEID = '440'
PKG = 'com.phs.global'
PKGVER = '1.0.121'
SDKV = '26111'
SDKVN = '26.11.1_beta_c2fedc'
UA = 'Dalvik/2.1.0 (Linux; U; Android 13; Pixel 7 Build/TQ3A.230805.001)'

def md5(s):
    return hashlib.md5(s.encode()).hexdigest()

def post(path, data, timeout=10):
    body = urllib.parse.urlencode(data).encode()
    req = urllib.request.Request(HOST + path, data=body, method='POST')
    req.add_header('Content-Type', 'application/x-www-form-urlencoded')
    req.add_header('User-Agent', UA)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode('utf-8', 'replace')
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode('utf-8', 'replace')
    except Exception as e:
        return 0, str(e)

def probe(tag, path, fields):
    code, txt = post(path, fields)
    print(f'[{tag}] {path} -> {code} {txt[:300]}')
    return txt

ts = str(int(time.time() * 1000))
sign = md5(GAMECODE + ts + SEC)

# 1. baseline minimal (ожидаем -900110)
probe('min', '/login/dirLogin', {
    'gameId': GAMEID, 'gameCode': GAMECODE, 'timeStamp': ts, 'sign': sign,
})

# 2. + package/sdks fields
ts = str(int(time.time() * 1000)); sign = md5(GAMECODE + ts + SEC)
probe('pkg+sdk', '/login/dirLogin', {
    'gameId': GAMEID, 'gameCode': GAMECODE, 'timeStamp': ts, 'sign': sign,
    'packageName': PKG, 'packageVersion': PKGVER,
    'sdkVersion': SDKV, 'sdkVersionName': SDKVN,
})

# 3. только sdkVersion/sdkVersionName поверх min
ts = str(int(time.time() * 1000)); sign = md5(GAMECODE + ts + SEC)
probe('sdk-only', '/login/dirLogin', {
    'gameId': GAMEID, 'gameCode': GAMECODE, 'timeStamp': ts, 'sign': sign,
    'sdkVersion': SDKV, 'sdkVersionName': SDKVN,
})

# 4. вариации имени/формата sdkVersion
for sv, svn in [('26111', '26.11.1_beta_c2fedc'),
                ('26.11.1', '26.11.1_beta_c2fedc'),
                ('26111', '26111')]:
    ts = str(int(time.time() * 1000)); sign = md5(GAMECODE + ts + SEC)
    probe(f'sdk {sv}/{svn[:12]}', '/login/dirLogin', {
        'gameId': GAMEID, 'gameCode': GAMECODE, 'timeStamp': ts, 'sign': sign,
        'packageName': PKG, 'packageVersion': PKGVER,
        'sdkVersion': sv, 'sdkVersionName': svn,
    })
