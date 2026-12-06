# SpatialVR v4 — 3D-браузер внутри комнаты + GitHub Actions

## Что нового в v4
- **Настоящий браузер прямо в 3D-комнате:** сайты (Google, YouTube, Википедия, SideQuest и любые другие) рисуются через скрытый нативный Android `WebView` прямо на 3D-панель в WebGL — больше никаких вылезающих 2D-окон и ошибки `ERR_BLOCKED_BY_RESPONSE`.
- **Полное управление 3D-браузером лучом:** клики по ссылкам/кнопкам на сайтах, прокрутка вверх/вниз (кнопками или стиком геймпада), кнопки «Назад», «Обновить», закладки и ввод с 3D-клавиатуры.
- **Облачная сборка через GitHub Actions (`.github/workflows/build.yml`):** APK собирается автоматически в облаке без нагрузки на телефон, и этот же пайплайн готов для подключения C++ NDK-сборки Monado.

## Как залить на GitHub с телефона (через Termux)

1. Зайдите на https://github.com/new с телефона, создайте новый репозиторий (например `SpatialVR`), **без** README.
2. В настройках GitHub → *Settings → Developer settings → Personal access tokens → Tokens (classic)* создайте токен с галочкой `repo`.
3. В Termux выполните:

```bash
pkg install -y git
rm -rf ~/SpatialVRLauncher_v4
unzip /storage/emulated/0/Download/SpatialVRLauncher_v4_Full.zip -d ~
cd ~/SpatialVRLauncher_v4
git init
git branch -M main
git config user.name "SpatialVR"
git config user.email "spatialvr@users.noreply.github.com"
git add .
git commit -m "SpatialVR v4: 3D Browser + GitHub Actions"
git remote add origin https://github.com/ВАШ_НИК/SpatialVR.git
git push -u origin main
```
*(Когда спросит пароль — вставьте созданный токен).*

4. Откройте свой репозиторий на GitHub → вкладка **Actions** → дождитесь зелёной галочки (2–4 минуты) → внизу в разделе **Artifacts** скачайте `SpatialVR-v4-debug-apk`.

## Локальная сборка в Termux (как раньше)

```bash
cd ~/SpatialVRLauncher_v4
cp ~/SpatialVRLauncher_v3/local.properties ./ 2>/dev/null || true
chmod +x build_termux.sh
./build_termux.sh
cp app/build/outputs/apk/debug/app-debug.apk /sdcard/Download/SpatialVR_v4.apk
```
