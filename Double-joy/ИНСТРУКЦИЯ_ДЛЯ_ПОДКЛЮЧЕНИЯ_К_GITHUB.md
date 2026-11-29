# Инструкция: подключение к GitHub (для следующего чата)

Это полная инструкция для восстановления связи с репозиторием GitHub **Slim-Sam/Double-joy** в новом чате. Содержит всё, что нужно для подключения и работы.

## 1. Репозиторий

- **Название:** Double-joy (проект «Двойная радость»)
- **Владелец:** Slim-Sam
- **URL (HTTPS):** https://github.com/Slim-Sam/Double-joy
- **SSH-URL:** git@github.com:Slim-Sam/Double-joy.git
- **Ветка по умолчанию:** `master`

## 2. Локальная копия в workspace

- **Путь:** `/home/user/Double-joy`
- Это partial clone (`blob:none`) — blob-ы не хранятся локально, тянутся по требованию.
- **Symlink ( восстанавливать после перезагрузки песочницы):**
  - `/home/user/double_joy_android_apk` → `/home/user/Double-joy/double_joy_android_apk`
- **Восстановитель SDK:** `/home/user/Double-joy/tools_restore_sdk.sh` (восстанавливает Android SDK в `/tmp`).

## 3. DETИ: два способа подключения к GitHub

### Способ А — SSH (рекомендуется для git-операций)

**Файл приватного ключа:** `/home/user/double_joy_ssh_key`

**Содержимое ключа:** OpenSSH-приватный ключ (`-----BEGIN OPENSSH PRIVATE KEY-----`).

**Способы использования:**

1. **Указать ключ прямо в вызове git:**
   ```bash
   GIT_SSH_COMMAND="ssh -i /home/user/double_joy_ssh_key -o IdentitiesOnly=yes" \
   git -C /home/user/Double-joy fetch origin
   git -C /home/user/Double-joy push origin master
   ```

2. **Настроить ssh-agent / default key:**
   ```bash
   # ключ должен иметь права 600
   chmod 600 /home/user/double_joy_ssh_key
   # подключить ключ
   eval "$(ssh-agent -s)"
   ssh-add /home/user/double_joy_ssh_key
   # проверить
   ssh -T git@github.com   # должно выдать имя пользователя GitHub
   ```

3. **Добавить ключ в ~/.ssh/config (один раз):**
   ```
   Host github.com
       HostName github.com
       User git
       IdentityFile /home/user/double_joy_ssh_key
       IdentitiesOnly yes
   ```
   Затем стандартные `git fetch/push` работают без дополнительных параметров.

**Проверка SSH-соединения:**
```bash
ssh -i /home/user/double_joy_ssh_key -T git@github.com
```
Результат: `Welcome, <имя_пользователя>!` — SSH работает.

### Способ B — PAT (Personal Access Token, для HTTPS/API)

**Файл PAT:** `/home/user/.builtin_pat.backup`

**Содержимое:** `<PAT>`

**Использование для HTTPS-доступов:**

1. **Скачивание через API (curl):**
   ```bash
   curl -s -H "Authorization: token <PAT>" \
     https://api.github.com/repos/Slim-Sam/Double-joy
   ```

2. **Гит через HTTPS с токеном:**
   ```bash
   git -C /home/user/Double-joy \
     -c http.extraheader="Authorization: token <PAT>" \
     fetch origin
   ```

3. **Для push через HTTPS (если remote задан как https://...):**
   ```bash
   git -C /home/user/Double-joy remote set-url origin \
     https://<имя_пользователя>:<PAT>@github.com/Slim-Sam/Double-joy.git
   ```
   (заменяя `<имя_пользователя>` и `<PAT>` на реальные; PAT = строка из файла `.builtin_pat.backup`).

## 4. Восстановление git-config после перезагрузки

После перезагрузки песочницы `git config` может теряться. Восстановите:

```bash
cd /home/user/Double-joy

# remote
git remote remove origin 2>/dev/null || true
git remote add origin git@github.com:Slim-Sam/Double-joy.git

# identity
git config user.name  "Slim-Sam"
git config user.email "<email>"

# partial clone + sparse (если нужно)
git config --local remote.origin.promisor true
git config --local remote.origin.partialclonefilter blob:none
```

## 5. Ветки

- **master** — основная рабочая ветка (последний релиз v1.0.47).
- **gpassport-re** — ветка с gpassport-исследованием (задел).
- Переключиться: `git checkout master` / `git checkout gpassport-re`.

## 6. Проверка подключения (полная)

```bash
cd /home/user/Double-joy

# SSH-проверка
ssh -i /home/user/double_joy_ssh_key -T git@github.com

# fetch через SSH
GIT_SSH_COMMAND="ssh -i /home/user/double_joy_ssh_key -o IdentitiesOnly=yes" \
  git fetch origin

# статус
git status
git log --oneline -5

# ветки
git branch -a
```

## 7. Последние релизы (для справки)

- **v1.0.47** (id 462329763, коммит `4c1b11a`) — актуальный релиз.
- APK-ассет: `Double-joy_1.0.47.apk`.
- Ссылка на релиз: https://github.com/Slim-Sam/Double-joy/releases/tag/v1.0.47
- Скачать APK: https://github.com/Slim-Sam/Double-joy/releases/download/v1.0.47/Double-joy_1.0.47.apk

## 8. Важные примечания

- **Push Protection (GH013):** PAT в коммите отклоняется GitHub. Не вставляйте PAT в коммите. Используйте `GIT_SSH_COMMAND` или `http.extraheader`.
- **Kириллические пути:** в `git ls-tree`/`git status` пути с кириллицей эскейпятся — используйте `-c core.quotePath=false`.
- **Partial clone:** blob-ы тянутся по требованию; `git gc`/очистка может удалить локальные blob-ы — для push релиз-ассетов используйте `?name=` + `--data-binary` при загрузке через API.
- **Ссылка на игру Last Asylum: Plague:** `https://apkpure.com/last-asylum-plague/com.phs.global` (package `com.phs.global`, разработчик Clouldwalker Ltd).

## 9. Краткая команда-шпаргалка

```bash
# Подключиться (SSH) и получить state
cd /home/user/Double-joy
GIT_SSH_COMMAND="ssh -i /home/user/double_joy_ssh_key -o IdentitiesOnly=yes" git fetch origin
git status
git log --oneline -5

# Пуш
GIT_SSH_COMMAND="ssh -i /home/user/double_joy_ssh_key -o IdentitiesOnly=yes" git push origin master

# Проверка SSH
ssh -i /home/user/double_joy_ssh_key -T git@github.com
```
