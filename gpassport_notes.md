# gpassport / LAAS API — результаты (2026-11-29)

## Хосты (ВСЕ *.37games.com, тип по subdomain-роутеру `o00Oo0o0/OooOOO`)
- **gpassport.37games.com** — логин: `login/dirLogin`, `login/sdk_login`, `direct_login`, `register/sdk_register`, `email_login/sdk_login`, `phone_login/sdk_login`, `auto_login_v2/sdk_login`. Корень=`ok`, неизв. путь=`Oops...`
- **geventsapi.37games.com** — RPC-шлюз (path→`module:method`): `sdkInit` (конфиг!), `sdkInit/reserveDomain`, `sdkInit/enterServer`, `sdkInit/checkTca` → `{"result":1,"code":1,"msg":"success","data":{...}}`. Неизв. метод → `METHOD NOT EXIT sdk:startup`.
- **gcollect.37games.com** — `dm/fp` → `{"result":1,"msg":"success","data":{"serverToken":"<40hex>"}}` (свежий токен каждый раз).
- **gstore / gfbapps / gabres / gsupport / metadata / gcollectdata(NXDOMAIN)** — прочие сервисы; metadata → JSON `{code:-1,data:[],msg:"Oops!"}`.
- Ранее: h5/h5.37games/h5.laasglobal = отладочный var_dump PHP; www.* = молчащий portal.

## Конфиг (resources.arsc, string-ресурсы, парсер в сессии)
- **PRODUCTID (gameId) = `440`**
- GAMECODE = `xdgslg`; PTCODE = `global`
- SECRETKEY = `xdgslg@37global.com` (ENC→decrypt); PASSPORTKEY = `37jpgames!@gm99^&mobile`
- LOGIN_SALT = `#7A3*U!yE@lapslg` (ENC:…)
- RSA_SECRETKEY = ENC:(длинный RSA)
- APPFLYER_KEY=`t26hMEcLXrSRkqc44addKL`; FACEBOOK_APP_ID=`1371645734966138`
- USER_MODE=2; LANGUAGE=0
- **Имена параметров**: PARAMS_PRODUCTID=`GAME_ID`, PARAMS_GAMECODE=`GAME_CODE`, PARAMS_PTCODE=`PT_CODE`, PARAMS_SECRETKEY=`TXSECRET`, PARAMS_APP_PACKAGE_NAME=`APP_PACKAGE_NAME`, PARAMS_PASSPORTKEY=`PASSPORTKEY`, PARAMS_SERVICE_TYPE/STATE/TYPE/ID
- Манифест: LAASGlobal.SLD=globallap, PublishPlatform=googlePlay, Store=googlePlay; app=`com.games37.sdk.SdkMultiDexApplication`

## Цепочка ошибок gpassport (dirLogin, form-urlencoded)
1. нет sign → `Missing Sign Signature[-900104]`
2. gameId не число/нет в БД → `Wrong game ID[-900103]`
3. gameId числовое, нет в БД → `Failed to acquire Secret Key[-900105]`
4. **gameId=440 (и ≥109 серия)** → `Package info is empty[-900110]` ← ТЕКУЩИЙ БЛОКЕР
5. лишний/незнакомый param (devicePlate, полный набор) → `missing parameter[-900100]`
- email_login/sdk_login: нет `email` → `Invalid e-mail`; с `email` → `Unknown error`
- phone_login/sdk_login → `Parameters error[-900122]`

## Шифрованный envelope (DefNetEncryptService, `o000O0/OooO0OO`)
- **ВНЕШНИЙ POST**: `{packageName, gameId, apiSecretVersion:"2.0", params, paramSign, sign}` (поле `paramSign` внутренний, `sign` внешний — принимается любой непустой? проверить строгость)
- **params** = base64(AES/CBC/PKCS7(key=iv=`xdgslg@37global.`)) от JSON inner-карты
- inner-карта = исходные поля + `{packageName, gameId, apiSecretVersion}` + `paramSign=md5(TreeMap k=v URLEncoder + SECRETKEY)`
- Отправка без внешнего gameId → `Wrong game ID`; с внешним → доходим до `Package info`
- Набор шифрования (addEncryptedIfNeed): `direct_login`, `login/sdk_login`, `add_server`

## reserveDomain (geventsapi, `GlobalDomainManager.OooO00o(String,cb)`)
- sign = md5(packageName + device + PRODUCTID + ts + packageVersion + SECRETKEY), device=`SDKInformation.OooO()`
- поля: timeStamp, gameId, packageName, packageVersion, sign → всегда `success data:{}`

## directLogin (BaseLoginImpl, путь direct_login)
- Bundle: loginId, timeStamp, gpid, gameCode, gameId, sign; setThirdPlatform("mac")
- sign-сырьё ~ md5(loginId+ts+gpid+gameCode+gameId+SECRETKEY) — уточнить порядок

## Прочее
- sdkInit (geventsapi) data: ATT_INFO{eventName:sdk_init_net,isATTRequest:1}, CUSTOM_DIALOG:0, PROTOCOL_POPUP:null, PROTOCOL_POPUP_SWITCH:0, RULE_STYLE:0
- sdkInit/enterServer → `{sdkPopup:[]}`
- dm/fp sign-кандидат: md5(packageName+packageVersion+gameId+ts+device+SEC) (как reserveDomain) — успех на gcollect (м.б. без строгой проверки)
- sdkInit/reserveDomain на gpassport → Oops (только geventsapi)
- login/dirLogin ∈ web-HashSet (route type==3) — но работает на gpassport
- subdomain-роутер: имя→type: gpassport=1,metadata=12,gsupport=2,gstore=5,geventsapi=7,gcollectdata=8,gcollect=11,gfbapps=4; type→subdomain switch: 1=metadata?..9=gpassport (уточнить); default='gpassport'
- CDN: `ysdg-37games.akamaized.net/puzzles/hw/android/VersionTime.txt`=3.8.293; review=5.0.396; luascript.assetbundles → 404 (путь иной)
- PackageFileList.bin (APK TextAsset) — 2157 entry, содержит luascript*.assetbundles
- arsc-парсер: global pool@12 → package@12+gsz (hsize288) → typeStrings/keyStrings → type chunks type_id=18 ('string')

## Следующие шаги
1. Побить `Package info is empty`: (а) найти ЭНДПОИНТ, который заполняет package info (возможно geventsapi `sdkInit/*` c package-полями, или `river_sdk/execute`), (б) либо параметр/значение, которое сервер читает как package info (попробовать `packageInfo` JSON, `APP_PACKAGE_NAME` в encrypted-inner, hash/подпись APK — GetAndroidSignature), (в) проверить strictness sign — может внешний sign валидируется и наш неверный → «пустой» результат конвейера.
2. После dirLogin: loginToken → protobuf Login на гейт puzzles-gate-glb.37games.com:8085 → CardMasterInfo/Start → руки.

## ДОПОЛНЕНИЕ (тот же день)
### V3-шифрование (NetEncryptServiceV3, `o000O0/OooOOO`)
- Заголовки: `X-Encrypt-Version: 3.0`, `X-Encrypt-Key: base64(RSA_PKCS1v15(encryptKey, pubkey))`, `X-Encrypt-Native: 1`
- encryptKey (случайный AES-key) → тело: `encData = base64(AES/CBC(plaintext, key=encryptKey, IV='1234567890123456'))`
- pubkey = DataMap['RSA_SECRETKEY'] → ENC: decrypt PASSPORTKEY → PEM
- V1-набор путей (addEncryptedIfNeed): direct_login, login/sdk_login, add_server

### Полный список public params (RequestEntity.putPublicParams)
packageName, gpid, gaid, oaid, isTrackEnabled, installTime, installSource, mac, packageVersion,
publishPlatForm, phoneModel, androidid, ueAndroidId, imei, netType, apps, customUserId, language,
country, osVersion, sdkVersion, sdkVersionName, PTCODE, ptCode, devicePlate(!→missing param),
channelId, channelParam, timeZone, battery, ratio, isFirst, Isdblink, deepLinkURL, appLanguage,
thirdPlatForm, advertiser, userMode, cid=1688, jgPid, isVpnOn, serverToken, clientFp, phoneBrand, phoneTablet

### sdkInit/enterServerV2 (geventsapi) — полный конфиг:
- taList: gameId=440, **packageNames=com.phs.global** (сервер ЗНАЕТ пакет!), tcaAction=gameButton, platformId=8
- deepLinkPopup → https://gevents.globallap.com/tanping/transfer.html (404 — только ссылка)
- appScore→«参数错误» (нужны параметры), sdkPopup/gameButton/pushPermissionsPopup
- device в riverSdk-конфиге='ios' (дефолт, не наш параметр)

### Хронология ошибок gpassport (dirLogin/install_info/create_character/add_server/startup_login_cv)
-900104(no sign) → -900103(gameId) → -900105(secret) → **-900110 package info** → -900100(devicePlate/missing)
- devicePlate в public-параметрах ВСЕГДА вызывает -900100 (сервер требует пару — не найдено)
- email→Unknown error (после валидации), phone→-900122

### Что НЕ снимает -900110 (проверено)
packageVersion/versionName/versionCode/packageCode в любом месте; packageName-варианты (16 шт);
gameCode-варианты (10 шт); полный public-набор; install_info-цепочка; encrypted-inner с package-полями;
reserveDomain; подпись APK (нет META-INF cert — v2/v3 only); devicePlate-компаньоны (15).

### Следующие шаги
1. Найти endpoint-ЗАПИСЬ package info (кандидаты: неизвестные методы gpassport/gcollect/gstore;
   `river_sdk/execute` c правильным action — ActionFactory; `ps.gif`; `hardware/report`).
2. Или V3-шифрование на gpassport (расшифровать RSA_SECRETKEY → pubkey → X-Encrypt-Key) —
   может сервер принимает login ТОЛЬКО в V3 и «package info» = следствие неполного V3-декода.
3. appScore/popupScore нужные params (из SDK-билдера appScore).
4. После loginToken → protobuf Login на гейт.

## ХОД РАБОТЫ 2 (продолжение)
### ★ email_login — ПОЛНОСТЬЮ РАБОЧИЙ ФЛОУ (обходит валидацию до кода!)
- `email_login/send_ebl` email=... → `{"result":1,"msg":"success"}` (rate-limit 1/min)
- Реальное письмо: тема «《Last Asylum: Plague》 verification code：XXXXXX», от global.no-reply@email.37games.com, текст "Verification code: X (validity 5 minutes)"
- временный ящик: mail.tm API → /tmp/mail_tm.json (token), домен euploading.com
- `email_login/sdk_login` email+code: неверный код → `Wrong verification code` (data.code=присланный);
  **верный код → Package info[-900110]** — код проверяется ДО package, после — стена
- Поля из билдера: emailLogin={autoLoginId, email, code, checkIsBind, timeStamp, gameCode, gameId, sign}
- normalLogin={loginName, loginPwd, emailKey, emailCode, ...}; phoneLogin={autoLoginId, phone, code, phoneCode, ...}

### center/* (web-роутер, gpassport)
- `center/user_info` → «Please read Terms of Use and Privacy Policy first.» → **+terms=1 → Please log in[-900607]** (нужна web-сессия/кука)
- `center/servicePrivicy/service` и `/privicy` → HTML страницы (реальные)
- `center/user_info/completion_url`: нужен `callback` (все URL → «callback param invalid», формат неизвестен)

### river_sdk/execute (geventsapi RPC)
- параметр НЕВНУТРИ form — тело: `params={"action":"..."}` (JSON) → `msg:"ACTION NOT EXISTS"`
- без params-json → `EXECUTE ERROR-ActivityFactory ACTION NOT EXISTS`
- перебрано40+ action-значений и22 имени параметра → все NOT EXISTS (белый список сервера неизвестен)
- клиентские TCA-actions: refreshRiverSdk, sdkPopup, appScore, openRule, uploadLog, gameButton, popupScore, deeplinkPopup, dummyAction

### Манифест (63 meta-data, AXML-walk исправлен)
- RiverSDK.DeepLink=LAASGlobal.DeepLink=**globalphslink**; PreRegisterId=google.reg.package
- PUSH_APPID=suMVlqOthz8zJXmmJI8vQ8, PUSH_APPKEY=vxnux7yg4A7OPC9IB3brP9, PUSH_APPSECRET=EqOgfGvIbSAiVMzVmAZim8
- LAASGlobal.SLD=globallap; PublishPlatform/Store=googlePlay; versionCode=121, versionName=1.0.121
- billing 9.1.0; riversdk patch 1.15.0-mpstrip; Firebase components
- **Только через AXML: header type3 → pool @hs (type1, strCount@+8!) → START_ELEMENT ext @off+16, attrs @ext+attrStart(20)**

### BrandConfig/URL
- TLD='.com' (o00Oo0o0/OooOOO.OooO0O0()); URL=ResourceUtils.getString(SLD)+'.com'
- passport.37games.com — НЕ существует; www.37games.com/home/* = catch-all portal (22360B)
- passport.html = www.37games.com/home/platform/passport.html (портал-ссылка, не логин)

### Проверено и НЕ сработало (сбор 2)
- devicePlate+15 компаньонов → всегда -900100; packageInfo как JSON/точечный/скобочный — стена
- loginId+gpid+9 формул sign (direct_login) → стена; autoLoginId → стена
- packageVersion: 3.8.293/5.0.396/1.0.41/121/293... → стена
- TXSECRET/GAME_ID/APP_PACKAGE_NAME/PASSPORTKEY маппинги → стена
- install_info url=9 источников → стена; ps.gif/hardware/report/checkTca → Oops/пусто
- RSA_SECRETKEY (ENC:2D4MAf23...,416B) — НИ ОДИН ключ не расшифровывает (PASS/SECRET/LOGIN/md5/sha256/iv-варианты) — V3 X-Encrypt-Key невозможен
- gameId sweep 1..600: -900105 везде, package-info у21,109,111,115,117-121,123,125... (серия109+)
  и440; **НИ ОДИН id не дошёл до стадии пароля**
- www/home/* → портал catch-all; gstore/config → msg:fail (всегда)

## ХОД РАБОТЫ 3
### SDKInformation.OooO00o(Context,String) — полный init (дамп)
- device (OooO0OO) ← `o0OoOo0.OooOoO()` (метод-ссылка без определения в dex — обфускация)
- **`laasglobal_platform_version_code` (integer) и `laasglobal_platform_version_name` (string)**
  — ресурсы платформы → поля OooOooo/OooOooO — вероятно, sdkVersion/sdkVersionName в запросах!
  (мои sdkVersion='121' были НЕ ТЕМИ)
- вызыватели: `SDKInformation.OooO0O0(Context,String)` ← `o00OOOo0/o000oOoO.execute()` ('com.lapslg.sdk.core.config.SDKConfig')
- прочие поля: PackageUtil.getPackageName/getVersionCode/getAppInstallTime/getAppInstallSource,
  PTCODE, screen resolution, push-токены...
- **НЕ ДОСТАНУТО**: значения laasglobal_platform_version_* (ARSC-парсер: get_id→None,
  ручной TYPE-chunk-walk: entriesStart=0 в чтении, иroguard читает entriesStart=0x114 —
  расхождение offsets/config; pool-поиск по x.y.z в utf8/utf16 → мусор)
- НАПРАВЛЕНИЕ: дописать ARSC-entry резолв (type 'integer' tid=11, key idx4714; 'string' tid=18, idx5341;
  global string pool для TYPE_STRING) → подставить в sdkVersion/packageVersion.

### (в силе) Package-стена — финальное подтверждение
ВСЕ флоу (password dirLogin, email+code ПОСЛЕ успешной верификации, direct_login,
auto_login_v2, install_info, create_character, add_server, startup_login_cv) → -900110.
gameId sweep: ни один id не проходит дальше. Поля package/ver/installTime/url/autoLoginId/loginId+gpid —
не влияют. Стена серверная (таблица package-info по gameId пуста на gpassport для этой игры).

## Сессия 29.11-2 (продолжение) — -900110 не снята

- **install_info подтверждён**: GET /install_info?gameId=440&gameCode=xdgslg&timeStamp=ts&sign=md5('440'+xdgslg+ts+SEC)&url=install_info → -900110(901). POST без параметров → -900104. **Плохой sign → ТОЖЕ -900110** — sign в install_info не валидируется до package check. zid/gc-wrong → -900110.
- **Второй reader package info**: `dmm_emulator_login/emulator_login` → -900110 (как dirLogin/install_info).
- **sdk_register**: формула sign верна (не -900104!), но → -900110(854/722). password/loginPwd md5 → -900110.
- **SDK-цепочка**: dm/fp → serverToken=d5f426ba… (120s) → sdkInit → success {serverToken, tca:{}, floatLayer:{}}; enterServer → success {tca:{}}; **dirLogin после цепочки → -900110(838)** — не помогает. checkTca → param error.
- **geventsapi**: sdkInit/createUpload → success data:{} (uploadId); td/upload → success; sdkInit/enterServerV2 → success {tca, floatLayer}; center_config/execute → get_center_param success (action игнорируется); gameList → METHOD NOT EXIT.
- **gactivityapi**: ajax/* (get_login_type/check_game) → System Error всегда (3 способа передачи, 2 хоста). game_list (POST) → `{"result":1,"data":"GAME_ID NOT EXISTS"}` (gameCode=xdgslg — видимо, для gactivity нужен другой идентификатор, game_id=195 пробовали — тоже System Error).
- **gstore/config** → `{"msg":"fail"}` (единственный живой gstore-путь).
- **river_sdk/execute** → `{"msg":"ACTION NOT EXISTS"}` (голый) / параметр action → `msg` пуст.
- **tcha_token=...&uid=440 → -900100** (uid лишний для gpassport).
- **devicePlate в dirLogin → ВСЕГДА -900100** (13 компаньонов — не спасает): это unknown-параметр для gpassport, а не требование.
- **APK cert**: apksigner → MD5=a1c04e92a3c2c8bf3f5fe7bef36f428f, SHA1=eee8032e323a22ec668ee5a78ae3100357e01ac0, SHA256=fb730a6316b40b6a2e3bd9391b6c2bc5d8027fc91d066a0fca098ede21f15f2c (Android test-key). В 13 параметров dirLogin/install_info не продвинул (-900110).
- **web_register terms=checked → Unknown error** (terms проходит валидацию!): 8 вариантов (md5/plain, email-, ptCode) — все Unknown error. uname=djoy_test_001.
- **web-флоу**: web_login → Unknown error (после валидации). get_login_type → System Error.
- **Полный dirLogin-GET-пример** из chunk_common.js: gameId=195, sdkVersion="v6.8.18", ~50 полей (включая loginToken, devicePlate=ios, originalModel…) → на 440 с loginToken=a*64 → -900110; без loginToken → -900100. Для 195 пример рабочий (другой SECRETKEY — неизвестен).
- **email flow**: send_email_code → success; одноразовый код (1/мин); sdk_login+code → -900110. Код 133382 использован (mail.tm 2/мин limit).
- **install_info sign = MD5 подтверждён** в dex (Oooo00o.OooOOO.OooO00o(String) → MessageDigest "MD5").
- **packageInfo.signatures/services в dex** — это Kotlin null-check строки androidx.credentials, НЕ серверные параметры. Мёртвый путь.
- **gfbapps/gabres/gcollectdata**: gfbapps → пустые ответы; gabres → 404 (статика); ps.gif → NXDOMAIN.

### Что осталось пробовать
1. **Кто пишет package info**: gstore/config (формат?), river_sdk action=..., gactivityapi (нужен верный gameId-идентификатор), web_register (нужен недостающий параметр — "Unknown error" ≠ wall).
2. uid_token_login/web_login — требует loginToken (выдаётся после полного логина — circular).
3. qr_code_login: need_qrcode → параметры qr, bind_qrcode — нужен телефон/сканер.
4. Пробовать web_register с параметром tcha_token (антибот) — web-форма шлёт tcha_token из капчи.
5. Полный GET-пример dirLogin для gameCode другого (195) — нужен SECRETKEY 195, неизвестен.
