#!/usr/bin/env bash
# CI 用: 起動済みのエミュレータに配布版 APK と確認用 APK (:e2e) を入れ、通しの確認 (#12) を動かす。
# 前提: emulator-start.sh で起動済み、localhost:3333 にサーバー (local-server)、APK はビルド済み。
#   APP_APK : 確かめる APK (既定: assembleRelease の出力)
#   LAN_SERVER : 端末から LAN のアドレスで見たサーバー (既定 http://10.0.2.2:3333 = エミュレータから見たランナー)。
#                電波を切る確認 (#37) とローカルネットワーク権限の確認 (#42) に使う。空にすると飛ばす
#   UPDATE_FEED_PORT : 新しい版の確認 (#147) の偽の応答を出すポート (既定 3335。APK は
#              -Pgiracle.updateCheckUrl=http://localhost:3335/latest.json で作る)。空にすると立てず、知らせの確認も飛ばす
#   PREV_APK : 上書き更新の確認 (D-075 の 3、D-080) の元にする前の版の APK (APP_APK と同じ鍵で署名したもの)。
#              空なら飛ばす。指定したのにファイルが無ければ (前の版を作れなかった) 失敗にする
#   ONLY_TEST : ReleaseAppTest のテストの名前。指定すると、それだけを流して終わる (古い Android で 1 つだけ見るとき。D-180)
# 結果は e2e-out/ (画面・logcat・crash バッファ) に置く。
set -uo pipefail
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
ADB="$SDK/platform-tools/adb"
AAPT2=$(ls -d "$SDK"/build-tools/*/aapt2 | sort -V | tail -1)
APP_APK=${APP_APK:-app/build/outputs/apk/release/app-release.apk}
LAN_SERVER=${LAN_SERVER-http://10.0.2.2:3333}
PREV_APK=${PREV_APK:-}
UPDATE_FEED_PORT=${UPDATE_FEED_PORT-3335}
# 偽の応答に入れる版。今の版より必ず新しい
UPDATE_FEED_VERSION=99.0.0
TEST_APK=$(ls e2e/build/outputs/apk/debug/*.apk | head -1)
APP_PKG=$("$AAPT2" dump packagename "$APP_APK")
TEST_PKG=$("$AAPT2" dump packagename "$TEST_APK")
OUT=e2e-out
mkdir -p "$OUT"
echo "app: $APP_PKG ($APP_APK)  test: $TEST_PKG ($TEST_APK)"

set -e
# 端末の localhost:3333 をランナーのサーバーにつなぐ (アプリが送る Origin が CORS_ORIGIN と一致する)
"$ADB" reverse tcp:3333 tcp:3333
# 新しい版の確認 (#147、D-086) の偽の応答。GitHub には問い合わせない。端末の localhost (adb reverse) で渡すのは、
# 10.0.2.2 (LAN のアドレス) だと Android 17 のローカルネットワーク権限 (#42) が要り、許可していない確認で届かないため
UPDATE_ARGS=()
if [ -n "$UPDATE_FEED_PORT" ]; then
  mkdir -p "$OUT/update-feed"
  printf '{"tag_name":"v%s","html_url":"https://github.com/1an28/giracle-frontend-kotlin/releases","prerelease":false,"draft":false}' \
    "$UPDATE_FEED_VERSION" > "$OUT/update-feed/latest.json"
  python3 -m http.server "$UPDATE_FEED_PORT" --bind 127.0.0.1 --directory "$OUT/update-feed" > "$OUT/update-feed.log" 2>&1 &
  UPDATE_FEED_PID=$!
  trap 'kill $UPDATE_FEED_PID 2>/dev/null || true' EXIT
  "$ADB" reverse tcp:$UPDATE_FEED_PORT tcp:$UPDATE_FEED_PORT
  UPDATE_ARGS=(-e updateVersion "$UPDATE_FEED_VERSION")
fi
"$ADB" install -r -t "$TEST_APK"
"$ADB" shell pm list instrumentation
# 送信を押した直後のスタックと描画の間隔を記録させる (SendTrace.profileAfterTap、#70、D-068)。利用者の端末では付かない
"$ADB" shell setprop log.tag.GiraclePerfTrace VERBOSE
# HTTP の 1 件ごとの待ち・接続・応答の時刻 (D-094。slow_load の手がかり)
"$ADB" shell setprop log.tag.GiracleNet VERBOSE
set +e
# logcat の入れ物 (エミュレータは 2M) は、実行の間にあふれて古い行が消える (#81)。
# 大きくしたうえで、実行の間ずっとファイルに流し続ける (終わってから -d で取り出すと、最後の数秒しか残らないことがある)
"$ADB" logcat -G 16M || echo "::warning::logcat の入れ物を大きくできなかった"
"$ADB" logcat -g || true
LOGCAT_PID=
# 実行の前に呼ぶ。入れ物を空にし、ファイルへ流し始め、始まりの印を書く
logcat_start() { # $1: 追記するファイル $2: 実行の名前
  "$ADB" logcat -c || true
  "$ADB" logcat >> "$1" 2>&1 &
  LOGCAT_PID=$!
  sleep 1
  "$ADB" shell log -t GiracleE2E "E2E-LOG start=$2"
}
# 実行の後に呼ぶ。終わりの印がファイルに届くまで待ってから止め、始まりと終わりの印がそろっているかを見る
logcat_stop() { # $1: ファイル $2: 実行の名前
  "$ADB" shell log -t GiracleE2E "E2E-LOG end=$2"
  for _ in $(seq 20); do grep -q "E2E-LOG end=$2" "$1" && break; sleep 0.5; done
  kill "$LOGCAT_PID" 2>/dev/null || true
  wait "$LOGCAT_PID" 2>/dev/null || true
  if grep -q "E2E-LOG start=$2" "$1" && grep -q "E2E-LOG end=$2" "$1"; then
    echo "logcat ($2): 始まりと終わりの印がそろっている (流す途中で logd に切られていない)"
  else
    # 結果の印が見つからない失敗が、ログの欠けによるものだと分かるようにする
    echo "::warning::logcat ($2) の始まりか終わりの印が無い。ログが欠けていて、下の「動いていない」の判定は当てにならない"
  fi
}

# 実行ごとに追記するので、前の実行 (手元で 2 回目を動かしたとき) の行を残さないよう空にしておく
: > "$OUT/logcat.txt"

app_version() { "$ADB" shell dumpsys package "$APP_PKG" | grep -m 2 -oE "version(Code|Name)=[^ ]+" | tr '\n' ' '; }
# 上書き更新で失わない (D-075 の 3、D-080)。前の版でログイン・設定・下書き・送信待ち (圏外) を作り、今の版を adb install -r で上書きして確かめる。
# 送信待ちを作るのに電波を切るので、LAN のアドレスのサーバーを使う
UPGRADE_RUN=0
if [ -n "$PREV_APK" ] && [ -n "$LAN_SERVER" ]; then
  if [ ! -f "$PREV_APK" ]; then
    echo "::error::前の版の APK ($PREV_APK) が無い。上の「Build previous release APK」が失敗した"
  else
    UPGRADE_RUN=1
    PREV_TAG=$(cat "$(dirname "$PREV_APK")/tag" 2>/dev/null || echo "?")
    # 2 つの APK を、このジョブで作った使い捨ての鍵で署名し直す (署名がそろわないと adb install -r が失敗する)。
    # debug 鍵を前の版と一緒にキャッシュしたときは、戻した鍵でも今の版と署名が合わなかった (原因は確かめていない。D-080)。
    # 手がかりとして、署名し直す前の証明書の指紋を出す
    APKSIGNER=$(ls -d "$SDK"/build-tools/*/apksigner | sort -V | tail -1)
    echo "署名し直す前の証明書: 前の版 $("$APKSIGNER" verify --print-certs "$PREV_APK" 2>/dev/null | grep -m1 SHA-256) / 今の版 $("$APKSIGNER" verify --print-certs "$APP_APK" 2>/dev/null | grep -m1 SHA-256)"
    KS="${RUNNER_TEMP:-/tmp}/e2e-upgrade.keystore"
    rm -f "$KS"
    keytool -genkeypair -keystore "$KS" -storepass e2e-pass -keypass e2e-pass -alias e2e -keyalg RSA -keysize 2048 \
      -validity 1 -dname "CN=e2e" > /dev/null 2>&1
    PREV_SIGNED="$OUT/prev-signed.apk"
    APP_SIGNED="$OUT/app-signed.apk"
    if "$APKSIGNER" sign --ks "$KS" --ks-pass pass:e2e-pass --ks-key-alias e2e --out "$PREV_SIGNED" "$PREV_APK" &&
       "$APKSIGNER" sign --ks "$KS" --ks-pass pass:e2e-pass --ks-key-alias e2e --out "$APP_SIGNED" "$APP_APK"; then
      echo "上書き更新の確認用に、2 つの APK を同じ使い捨ての鍵で署名し直した"
    else
      echo "::error::上書き更新の確認用の署名し直しが失敗した"
      UPGRADE_RUN=0
    fi
  fi
  if [ $UPGRADE_RUN = 1 ]; then
    "$ADB" uninstall "$APP_PKG" > /dev/null 2>&1
    # 権限は付けずに入れる (通知の権限の確認画面が出ることも確かめるため)
    "$ADB" install "$PREV_SIGNED"
    echo "上書き更新の確認: 前の版 $PREV_TAG ($(app_version))"
    logcat_start "$OUT/logcat.txt" upgrade
    "$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 -e lanServer "$LAN_SERVER" \
      -e upgradePhase before -e prevVersion "$PREV_TAG" -e class com.giracle.e2e.ReleaseAppTest#upgradeBefore \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument-upgrade-before.txt"
    if ! grep -q '^OK (' "$OUT/instrument-upgrade-before.txt"; then
      echo "::error::上書き更新の確認の前半 (前の版の操作、upgradeBefore) が失敗した"
    elif ! "$ADB" install -r "$APP_SIGNED"; then
      # 入らなかったまま後半を動かすと、前の版のまま確かめて通ってしまう
      echo "::error::今の版を前の版の上に入れられない (adb install -r)"
    else
      echo "上書き更新の確認: 上書きした後 ($(app_version))"
      "$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 -e lanServer "$LAN_SERVER" \
        -e upgradePhase after -e prevVersion "$PREV_TAG" -e class com.giracle.e2e.ReleaseAppTest#upgradeAfter \
        "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument-upgrade-after.txt"
    fi
    # 途中で失敗しても、後の確認を巻き添えにしないよう電波を戻す
    "$ADB" shell cmd connectivity airplane-mode disable
    logcat_stop "$OUT/logcat.txt" upgrade
  fi
fi
# 上書き更新の確認で入れたものは鍵が違うので、消してから入れる。
# 権限は付けずに入れる (通知の権限の確認画面が出ることも確かめるため)
[ $UPGRADE_RUN = 1 ] && "$ADB" uninstall "$APP_PKG" > /dev/null 2>&1
"$ADB" install -r "$APP_APK" || { echo "::error::確かめる APK を入れられない"; exit 1; }

if [ -n "${ONLY_TEST:-}" ]; then
  logcat_start "$OUT/logcat.txt" "$ONLY_TEST"
  "$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 \
    -e class "com.giracle.e2e.ReleaseAppTest#$ONLY_TEST" "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument.txt"
  logcat_stop "$OUT/logcat.txt" "$ONLY_TEST"
  "$ADB" pull "/sdcard/Android/data/$TEST_PKG/files/screenshots" "$OUT/" > /dev/null 2>&1 || true
  echo "::group::e2e の結果の印"; grep -o "E2E-RESULT .*" "$OUT/logcat.txt"; echo "::endgroup::"
  echo "::group::手がかり (操作・ダウンロード・権限・落ちた記録)"
  grep -E "GiracleE2E|AndroidRuntime|Download(Manager|Provider|Thread)|WRITE_EXTERNAL_STORAGE|GrantPermissions" "$OUT/logcat.txt" | tail -n 200
  echo "::endgroup::"
  grep -q '^OK (' "$OUT/instrument.txt" || { echo "::error::$ONLY_TEST が失敗した"; exit 1; }
  exit 0
fi

logcat_start "$OUT/logcat.txt" fast
t0=$(date +%s)
LAN_ARGS=()
[ -n "$LAN_SERVER" ] && LAN_ARGS=(-e lanServer "$LAN_SERVER")
"$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 "${LAN_ARGS[@]}" "${UPDATE_ARGS[@]}" \
  "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument.txt"
echo "e2e: $(( $(date +%s) - t0 ))s"
logcat_stop "$OUT/logcat.txt" fast

# よく使う作業を、遅い回線でも測る (D-046)。上の実行は端末の localhost (adb reverse) なので、通信をほぼ待たない。
# ランナーの上に遅延を足す中継 (latency-proxy.py、片道 150ms) を置き、端末の localhost:3334 をそこへつなぐ。
# エミュレータの遅延 (adb emu network delay) は効いたり効かなかったりしたので使わない (#57)
SLOW_OK=1
SLOW_PORT=3334
# 1 回目のクラッシュの記録を、消す前に取っておく (下のクラッシュの判定は crash.txt だけを見る)
"$ADB" logcat -b crash -d > "$OUT/crash.txt" 2>&1
python3 .github/scripts/latency-proxy.py $SLOW_PORT 127.0.0.1 3333 150 > "$OUT/latency-proxy.log" 2>&1 &
PROXY_PID=$!
sleep 1
"$ADB" reverse tcp:$SLOW_PORT tcp:$SLOW_PORT
proxy_check=$(curl -s --noproxy '*' -o /dev/null -w "%{http_code} %{time_total}" http://localhost:$SLOW_PORT/api/server/config)
echo "遅延の中継を通した問い合わせ (ランナーから。状態と秒): $proxy_check"
case "$proxy_check" in 200*) ;; *) echo "::error::遅延の中継が動いていない"; cat "$OUT/latency-proxy.log"; SLOW_OK=0 ;; esac
logcat_start "$OUT/logcat.txt" slow
t1=$(date +%s)
"$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 \
  -e class com.giracle.e2e.ReleaseAppTest#uxTasks -e uxServer "http://localhost:$SLOW_PORT" -e uxNet slow \
  "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument-slow.txt"
echo "e2e (遅い回線の ux): $(( $(date +%s) - t1 ))s"
kill $PROXY_PID 2>/dev/null || true
logcat_stop "$OUT/logcat.txt" slow
"$ADB" logcat -b crash -d >> "$OUT/crash.txt" 2>&1

# 極端に遅い回線で、読み込みの間に何が見えるかを測る (P-2 の残り、D-093)。片道 1000ms (往復 2 秒)・帯域 400kbps。
# 値の根拠は D-093 (Chrome DevTools の「3G」の遅延 2000ms・約 400kbps に合わせた)。測るだけなので、失敗しても警告にとどめる
VSLOW_PORT=3336
VSLOW_DELAY_MS=1000
VSLOW_KBPS=400
python3 .github/scripts/latency-proxy.py $VSLOW_PORT 127.0.0.1 3333 $VSLOW_DELAY_MS $VSLOW_KBPS > "$OUT/latency-proxy-vslow.log" 2>&1 &
VSLOW_PID=$!
sleep 1
"$ADB" reverse tcp:$VSLOW_PORT tcp:$VSLOW_PORT
echo "極端に遅い回線の中継を通した問い合わせ (ランナーから。状態と秒): $(curl -s --noproxy '*' -o /dev/null -w "%{http_code} %{time_total}" http://localhost:$VSLOW_PORT/api/server/config)"
logcat_start "$OUT/logcat.txt" vslow
t2=$(date +%s)
"$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 \
  -e class com.giracle.e2e.ReleaseAppTest#slowLoad -e uxServer "http://localhost:$VSLOW_PORT" -e uxNet very_slow \
  "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument-vslow.txt"
echo "e2e (極端に遅い回線の読み込み): $(( $(date +%s) - t2 ))s"
kill $VSLOW_PID 2>/dev/null || true
logcat_stop "$OUT/logcat.txt" vslow
"$ADB" logcat -b crash -d >> "$OUT/crash.txt" 2>&1

# 主な画面のアクセシビリティを ATF で調べ、問題を数える (accessibilityScan、D-143)。数えるだけなので、失敗しても警告にとどめる。
# 端末の設定を変えて 4 通りで回す (D-149): そのまま (base)・夜間モード (dark。アプリの配色の既定は端末に合わせる)・
# 文字の大きさ 1.3 (font130)・2.0 (font200。Android 14 からの最大)。終わったら端末の設定を元に戻す
A11Y_VARIANTS=${A11Y_VARIANTS:-base dark font130 font200}
a11y_reset() { "$ADB" shell cmd uimode night no > /dev/null 2>&1 || true; "$ADB" shell settings put system font_scale 1.0 || true; }
for v in $A11Y_VARIANTS; do
  a11y_reset
  case $v in
    dark) "$ADB" shell cmd uimode night yes ;;
    font130) "$ADB" shell settings put system font_scale 1.3 ;;
    font200) "$ADB" shell settings put system font_scale 2.0 ;;
  esac
  echo "a11y ($v): night=$("$ADB" shell cmd uimode night 2>/dev/null | tr -d '\r') font_scale=$("$ADB" shell settings get system font_scale | tr -d '\r')"
  logcat_start "$OUT/logcat.txt" "a11y-$v"
  t3=$(date +%s)
  "$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 -e a11y scan -e a11yVariant "$v" \
    -e class com.giracle.e2e.ReleaseAppTest#accessibilityScan \
    "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument-a11y-$v.txt"
  echo "e2e (アクセシビリティの確認、$v): $(( $(date +%s) - t3 ))s"
  logcat_stop "$OUT/logcat.txt" "a11y-$v"
  "$ADB" logcat -b crash -d >> "$OUT/crash.txt" 2>&1
done
a11y_reset
"$ADB" pull "/sdcard/Android/data/$TEST_PKG/files/screenshots" "$OUT/" > /dev/null 2>&1 || true

status=0
# 失敗したときの手がかりを、成果物を開かなくても CI のログで読めるように出す
show_clues() {
  echo "::group::失敗したときの画面の要素 (UI-DUMP)"
  grep -E "GiracleE2E: UI-DUMP" "$OUT/logcat.txt" | sed -E 's/.*UI-DUMP/UI-DUMP/' | tail -n 200
  echo "::endgroup::"
  echo "::group::logcat (アプリ・起動・クラッシュに関係する行)"
  grep -E "GiracleE2E|GiracleNav|AndroidRuntime|$APP_PKG|ActivityTaskManager: (START|Displayed)|ActivityManager: (Start proc|Process .* has died|Killing)" "$OUT/logcat.txt" | tail -n 150
  echo "::endgroup::"
  # アプリのプロセス (途中で作り直されたものも含む) の記録をすべて出す。プッシュ受信など、裏で起きたことを追うため
  pids=$(grep -oE "Start proc [0-9]+:$APP_PKG" "$OUT/logcat.txt" | grep -oE "[0-9]+" | tr '\n' '|' | sed 's/|$//')
  if [ -n "$pids" ]; then
    echo "::group::アプリのプロセスの記録 (pid: $pids)"
    grep -E "^[0-9-]+ [0-9:.]+ +($pids) " "$OUT/logcat.txt" | grep -vE "ImeTracker|FrameTracker|InputMethod" | tail -n 200
    echo "::endgroup::"
  fi
  # 送信待ち・接続・再同期の記録 (#101)。上の 2 つは最後の行だけなので、前半のテストの記録が押し出される。タグで絞って全部出す
  # 送信の経路 (GiracleSend、#94) も、どこまで進んだかを追えるよう同じところに出す
  echo "::group::送信・送信待ち・接続・再同期 (GiracleSend・Outbox・GiracleWs・GiracleSync・GiracleNav)"
  grep -E " (GiracleSend|Outbox|GiracleWs|GiracleSync|GiracleNav|GiracleUpdate) *: |TestRunner: (started|finished)|GiracleE2E: E2E-RESULT (offline|outbox|lan|send|upgrade)" "$OUT/logcat.txt" | tail -n 400
  echo "::endgroup::"
  echo "::group::プッシュ通知の受信 (UnifiedPush・Play 開発者サービス)"
  # Couldn't register / Missing registration id: 組み込みの配信が Play 開発者サービスから受けた失敗の理由 (タグは R8 で短くなる。#93)
  grep -E "GiraclePush|UnifiedPush|UP-|FirebaseReceiver|GCM|FCM|Couldn't register|Missing registration id" "$OUT/logcat.txt" | tail -n 80
  echo "::endgroup::"
  echo "::group::crash バッファ"; cat "$OUT/crash.txt"; echo "::endgroup::"
  # 終了時点の画面の要素 (resource-id・文字・クラス) の一覧
  echo "::group::画面の要素 (uiautomator dump)"
  "$ADB" shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  "$ADB" shell cat /sdcard/ui.xml > "$OUT/ui.xml" 2>&1
  grep -o '<node [^>]*' "$OUT/ui.xml" | sed -E 's/.*text="([^"]*)" resource-id="([^"]*)" class="([^"]*)" package="([^"]*)".*/id=\2 class=\3 text=\1 pkg=\4/' | head -n 120
  echo "::endgroup::"
}
# am instrument は失敗しても終了コードが 0 なので、出力で判断する
grep -q '^OK (' "$OUT/instrument.txt" || { echo "::error::配布版の確認 (e2e) が失敗した。成果物 e2e の instrument.txt と画面を見る"; status=1; }
[ $SLOW_OK = 1 ] || status=1
if [ -n "$PREV_APK" ] && [ -n "$LAN_SERVER" ]; then
  if [ $UPGRADE_RUN = 0 ]; then
    status=1
  elif ! grep -q "E2E-RESULT upgrade_test=done" "$OUT/logcat.txt"; then
    echo "::error::上書き更新の確認 (upgradeBefore / upgradeAfter、D-080) が通らなかった。instrument-upgrade-*.txt を見る"
    tail -n 40 "$OUT/instrument-upgrade-before.txt" "$OUT/instrument-upgrade-after.txt" 2>/dev/null
    status=1
  fi
fi
if ! grep -q '^OK (' "$OUT/instrument-slow.txt"; then
  echo "::error::遅い回線でのよく使う作業の測定 (uxTasks) が失敗した。instrument-slow.txt を見る"
  tail -n 40 "$OUT/instrument-slow.txt"
  status=1
fi
# プッシュ通知の登録の経過 (#93)。通ったときも出す: Play 開発者サービスの準備 (GCM-GMS) が遅れた回に、アプリのやり直しで有効になったかを読むため
echo "::group::プッシュ通知の登録の経過 (GiraclePush・GCM-GMS・失敗の理由)"
grep -E " (GiraclePush|GCM-GMS) *: |Missing registration id|E2E-RESULT push " "$OUT/logcat.txt" | tail -n 60
echo "::endgroup::"
# 条件付きの確認 (assume) は、飛ばされても「OK」になる。指定したのに動いていなければ失敗にする
echo "::group::e2e の結果の印"; grep -o "E2E-RESULT .*" "$OUT/logcat.txt"; echo "::endgroup::"
# よく使う作業の手数と時間 (D-046)。エミュレータの時間は絶対値ではなく、前の実行 (docs/UI_PRINCIPLES.md 9 章の基準) との比較に使う
echo "::group::よく使う作業の手数と時間 (ux)"
grep -oE "E2E-RESULT ux net=.*" "$OUT/logcat.txt" | sed "s/E2E-RESULT ux //"
# 手がかり: 再同期・スナップショットからの復元・アプリのプロセスの起動 (つなぎ直した後の切り替えの値を読むため)・送信の区切り (GiraclePerf、#70)
grep -E " I GiracleSync: | I GiraclePerf: | I GiracleE2E: E2E-RESULT ux|ActivityManager: Start proc [0-9]+:$APP_PKG" "$OUT/logcat.txt" | tail -n 60
echo "::endgroup::"
# 送信を押した直後の描画の間隔と、メイン・Default のスレッドのスタック (#70、D-068)。R8 の名前を mapping.txt で元に戻して出す
echo "::group::送信を押した直後のスレッドのスタック (GiraclePerfTrace)"
MAPPING=app/build/outputs/mapping/release/mapping.txt
RETRACE=$(ls -d "$SDK"/cmdline-tools/*/bin/retrace 2>/dev/null | sort -V | tail -1)
grep -E " GiraclePerfTrace: " "$OUT/logcat.txt" | sed -E 's/^.* GiraclePerfTrace: //' > "$OUT/perf-trace.txt"
if [ -n "$RETRACE" ] && [ -f "$MAPPING" ]; then
  "$RETRACE" "$MAPPING" "$OUT/perf-trace.txt" > "$OUT/perf-trace-retraced.txt" 2> "$OUT/retrace-err.txt" || echo "::warning::retrace が失敗した (下は元の名前のまま)"
  [ -s "$OUT/perf-trace-retraced.txt" ] || cp "$OUT/perf-trace.txt" "$OUT/perf-trace-retraced.txt"
else
  echo "retrace か mapping.txt が無いので、R8 の名前のまま出す (retrace=$RETRACE)"
  cp "$OUT/perf-trace.txt" "$OUT/perf-trace-retraced.txt"
fi
head -n 1500 "$OUT/perf-trace-retraced.txt"
echo "::endgroup::"
if [ $status = 0 ] && ! grep -q "E2E-RESULT ux_test=done net=fast" "$OUT/logcat.txt"; then
  echo "::error::よく使う作業の測定 (uxTasks) が最後まで動いていない"
  status=1
fi
if [ $status = 0 ] && ! grep -q "E2E-RESULT ux_test=done net=slow" "$OUT/logcat.txt"; then
  echo "::error::遅い回線でのよく使う作業の測定 (uxTasks) が最後まで動いていない"
  status=1
fi
if [ $status = 0 ] && [ -n "$LAN_SERVER" ] && ! grep -q "E2E-RESULT lan_test=done" "$OUT/logcat.txt"; then
  echo "::error::LAN のサーバーでの確認 (lanServerPermissionAndOfflineSend) が最後まで動いていない (飛ばされた?)"
  status=1
fi
if [ $status = 0 ] && [ -n "$LAN_SERVER" ] && ! grep -q "E2E-RESULT offline_start_test=done" "$OUT/logcat.txt"; then
  echo "::error::電波が無いときの起動の確認 (offlineColdStart) が最後まで動いていない (飛ばされた?)"
  status=1
fi
if [ $status = 0 ] && [ -n "$UPDATE_FEED_PORT" ] && ! grep -q "E2E-RESULT update_notice=done" "$OUT/logcat.txt"; then
  echo "::error::新しい版の知らせの確認 (#147) が最後まで動いていない (飛ばされた?)"
  status=1
fi
# 新しい版の確認の記録 (#147)。通ったときも出す (偽の応答への問い合わせが何回あったか)
echo "::group::新しい版の確認 (GiracleUpdate・偽の応答)"
grep -E " GiracleUpdate *: " "$OUT/logcat.txt" | tail -n 20
[ -n "$UPDATE_FEED_PORT" ] && tail -n 20 "$OUT/update-feed.log"
echo "::endgroup::"
# 権限の確認画面の「許可」・「許可しない」を押しても閉じなかった回 (#126)。通ったとき (押し直して閉じた) も出す。
# テストが logcat に書く PERM-CLUE begin / end の印の間から、押し直した回 (attempts=2 以上)・アクセシビリティの操作で押した回・閉じられなかった回 (ok=false) だけ、
# 権限の画面のプロセス (begin の pc_pid) の行と、窓・入力・画面遷移に関わるタグの行を出す
if grep -q "E2E-RESULT permission_tap_stuck" "$OUT/logcat.txt"; then
  echo "::warning::権限の確認画面の「許可」か「許可しない」を押しても閉じない回があった (#126)。$(grep -oE 'E2E-RESULT permission_tap_stuck .*' "$OUT/logcat.txt" | head -1)"
fi
# 確認画面の窓が入力の側に無い (D-156) か、タップが捨てられて (D-128)、アクセシビリティの操作で押した回。通っても見えるように警告にする
if grep -q "E2E-RESULT permission_a11y_click" "$OUT/logcat.txt"; then
  echo "::warning::権限の確認画面がタップを受け取れない状態で、アクセシビリティの操作で押した (#126、D-128、D-156)。$(grep -oE 'E2E-RESULT permission_a11y_click .*' "$OUT/logcat.txt" | head -1)"
fi
echo "::group::権限の確認画面を押しても閉じなかった回の記録 (PERM-CLUE、#126)"
awk -v tags=' (GiracleE2E|TestRunner|ActivityTaskManager|ActivityManager|WindowManager|InputDispatcher|InputReader|InputManager|ViewRootImpl|PermissionController[A-Za-z]*|GrantPermissions[A-Za-z]*) *: |permissioncontroller' '
  function flush(note) { print buf; if (note != "") print note; print "----" }
  /GiracleE2E: PERM-CLUE begin/ {
    if (inwin && stuck) flush("(終わりの印が無い。途中で例外が出た可能性)")
    inwin = 1; stuck = 0; buf = $0; split("", pids)
    if (match($0, /pc_pid=.*/)) { m = split(substr($0, RSTART + 7), a, " "); for (i = 1; i <= m; i++) pids[a[i]] = 1 }
    next
  }
  /GiracleE2E: PERM-CLUE end/ {
    if (inwin && (stuck || $0 ~ /ok=false/ || $0 ~ /attempts=[2-9]/)) { buf = buf "\n" $0; flush("") }
    inwin = 0; next
  }
  inwin && ($0 ~ tags || ($3 in pids)) { buf = buf "\n" $0; if ($0 ~ /E2E-RESULT permission_(tap_stuck|a11y_click)/) stuck = 1 }
  END { if (inwin && stuck) flush("(終わりの印が無い。途中で例外が出た可能性)") }
' "$OUT/logcat.txt" | head -n 1500
echo "::endgroup::"
# 押しても閉じなかった回 (窓が無くて点を押さなかった回も) に残した、入力の側から見た確認画面の窓と受け皿 (dumpsys input の 1 窓 1 行。D-128)。全体は成果物の perm-*.txt
for f in "$OUT"/screenshots/perm-*-input.txt; do
  [ -f "$f" ] || continue
  echo "::group::入力の側の確認画面の窓 ($(basename "$f"))"
  grep -E "GrantPermissionsActivity|ActivityRecordInputSink" "$f" | cut -c1-1500 | head -n 20
  echo "::endgroup::"
done
# 送信がサーバーで見つからなかった回の、その後の行方 (#94)。遅れて届いたか・本文が違うものが届いたか・無いままか
if grep -q "E2E-RESULT send_server" "$OUT/logcat.txt"; then
  echo "::warning::送信がサーバーで見つからなかった (#94)。$(grep -oE 'E2E-RESULT send_server .*' "$OUT/logcat.txt" | head -1)"
fi
# 送信ボタンを押し直した回 (#94)。通っても見えるように警告にする
if grep -q "E2E-RESULT send_tap_retry" "$OUT/logcat.txt"; then
  echo "::warning::送信ボタンを押しても受け付けられず、押し直した (#94)。$(grep -oE 'E2E-RESULT send_tap_retry .*' "$OUT/logcat.txt" | head -1)"
fi
# 上書き更新で失わない (D-080)。通ったときも、何が残ったかを出す
echo "::group::上書き更新 (upgrade)"
grep -oE "E2E-RESULT upgrade.*" "$OUT/logcat.txt" | sed "s/E2E-RESULT //"
echo "::endgroup::"
# 極端に遅い回線での読み込みの見え方 (P-2、D-093)。測るだけなので、通らなくても警告にとどめる
echo "::group::極端に遅い回線での読み込み (slow_load)"
grep -oE "E2E-RESULT ux net=very_slow .*|E2E-RESULT slow_load.*" "$OUT/logcat.txt" | sed "s/E2E-RESULT //"
# 手がかり: その間のリアルタイム接続と再同期の記録 (接続の知らせが出続けた理由を読むため)
sed -n '/E2E-LOG start=vslow/,/E2E-LOG end=vslow/p' "$OUT/logcat.txt" | grep -E " (GiracleWs|GiracleSync|GiracleNav) *: |GiracleE2E: 待つ|ActivityManager: Start proc [0-9]+:$APP_PKG" | tail -n 80
echo "--- HTTP の 1 件ごと (GiracleNet、D-094。ms: 送り始めてから / wait: 送るまでに待った時間 / queued: そのうち同時の上限で並んだ時間 (D-099。アプリの中で待たせた分は net held の行、D-194) / connect: 接続を作った時間)"
sed -n '/E2E-LOG start=vslow/,/E2E-LOG end=vslow/p' "$OUT/logcat.txt" | grep -E " GiracleNet *: " | sed -E 's/^([0-9-]+ [0-9:.]+) +[0-9]+ +[0-9]+ [A-Z] GiracleNet *: /\1 /' | tail -n 300
echo "::endgroup::"
# リアルタイム接続が断られていたら、測った値は WebSocket 無しのもの (Origin が CORS_ORIGIN に無いなど。local-server の ORIGIN を見る)
if sed -n '/E2E-LOG start=vslow/,/E2E-LOG end=vslow/p' "$OUT/logcat.txt" | grep -q "GiracleWs.*403"; then
  echo "::warning::極端に遅い回線の測定の間、リアルタイム接続がサーバーに断られた (403)。値は WebSocket 無しのもの"
fi
if ! grep -q "E2E-RESULT slow_load_test=done net=very_slow" "$OUT/logcat.txt"; then
  echo "::warning::極端に遅い回線での読み込みの測定 (slowLoad、D-093) が最後まで動いていない。instrument-vslow.txt の終わり:"
  tail -n 30 "$OUT/instrument-vslow.txt"
fi
# 画面のアクセシビリティ (D-143)。画面ごとの数と、同じ要素・同じ確認をまとめた問題の一覧 (全部は成果物の screenshots/a11y-<variant>.txt、画面写真は a11y-<variant>-<screen>.png)
for v in $A11Y_VARIANTS; do
  echo "::group::アクセシビリティ (a11y、ATF、$v)"
  grep -oE "E2E-RESULT a11y variant=$v .*|E2E-RESULT a11y_skip variant=$v .*" "$OUT/logcat.txt" | sed "s/E2E-RESULT //"
  # 合計 (画面ごとの数を足したもの。layout は文字の重なり・押し縮め・はみ出しを見る独自の確認 LayoutCheck)
  grep -oE "E2E-RESULT a11y variant=$v .*" "$OUT/logcat.txt" | awk -v v="$v" '{
      for (i = 1; i <= NF; i++) { split($i, kv, "="); if (kv[1] == "errors") e += kv[2]; if (kv[1] == "warnings") w += kv[2]; if (kv[1] == "layout") o += kv[2] }
      n++ } END { printf "a11y_total variant=%s screens=%d errors=%d warnings=%d layout=%d\n", v, n, e, w, o }'
  echo "--- 問題 (種類 確認 結果の番号 要素。画面をまたいで同じものは 1 つにまとめ、出た回数を前に付ける)"
  grep -oE "E2E-RESULT a11y_issue variant=$v .*" "$OUT/logcat.txt" | sed -E 's/.*a11y_issue variant=[^ ]+ screen=[^ ]+ //; s/ bounds=[^ ]+//' | sort | uniq -c | sort -rn | head -n 200
  echo "::endgroup::"
  skipped=$(grep -c "E2E-RESULT a11y_skip variant=$v " "$OUT/logcat.txt" || true)
  if [ "$skipped" -gt 0 ]; then
    echo "::warning::アクセシビリティの確認 ($v) で、開けずに数えられなかった画面が $skipped 個ある (D-208): $(grep -oE "E2E-RESULT a11y_skip variant=$v .*" "$OUT/logcat.txt" | grep -oE 'screen=[^ ]+' | cut -d= -f2 | tr '\n' ' ')"
  fi
  if ! grep -q "E2E-RESULT a11y_test=done variant=$v " "$OUT/logcat.txt"; then
    echo "::warning::アクセシビリティの確認 (accessibilityScan、D-143、$v) が最後まで動いていない。instrument-a11y-$v.txt の終わり:"
    tail -n 30 "$OUT/instrument-a11y-$v.txt"
  fi
done
# 常時接続で画面を閉じたときのプロセスのメモリ (D-148)。Android 18 で、見える画面の無いプロセスに限度が付いたため。
# 前面 (fg)・背面に回した直後 (bg)・通知を受けた後 (bg_after_notify)。全文は成果物の screenshots/mem-*.txt
echo "::group::メモリ (常時接続、D-148)"
grep -oE "E2E-RESULT memory .*" "$OUT/logcat.txt" | sed "s/E2E-RESULT //"
for f in "$OUT"/screenshots/mem-*-meminfo.txt; do
  [ -f "$f" ] || continue
  echo "--- $(basename "$f") (App Summary と limit を含む行)"
  sed -n '/App Summary/,/TOTAL SWAP/p' "$f"
  grep -i "limit" "$f"
done
for f in "$OUT"/screenshots/mem-*-limiter.txt; do
  [ -f "$f" ] || continue
  echo "--- $(basename "$f")"; head -n 40 "$f"
done
# 限度で終わらされたか (ApplicationExitInfo の REASON_MEMORY_LIMITER)。理由の名前は確かめていないので、それらしい行を広く拾う
"$ADB" shell dumpsys activity exit-info "$APP_PKG" > "$OUT/exit-info.txt" 2>&1
grep -iE "reason|limiter" "$OUT/exit-info.txt" | sort | uniq -c | head -n 30
echo "::endgroup::"
# 電波が無いときの起動 (#82、P-2)。前回の内容が見え続けるか・電波が戻ったら操作なしで最新になるか
echo "::group::電波が無いときの起動 (offline_start)"
grep -oE "E2E-RESULT offline_start .*" "$OUT/logcat.txt" | sed "s/E2E-RESULT //"
echo "::endgroup::"
[ $status = 0 ] || show_clues
if grep -q "Process: $APP_PKG" "$OUT/crash.txt"; then
  echo "::error::アプリが落ちた (crash.txt。R8 のスタックトレースは mapping.txt で戻せる)"
  cat "$OUT/crash.txt"
  status=1
fi
# 落ちはしないが、アプリ全体の裏の処理から想定外の例外が漏れた (D-036)。見逃さないよう失敗にする
if grep -q "GiracleUncaught" "$OUT/logcat.txt"; then
  echo "::error::想定外の例外が記録された (GiracleUncaught。D-036)"
  grep -A 30 "GiracleUncaught" "$OUT/logcat.txt" | head -n 80
  status=1
fi
exit $status
