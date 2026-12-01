#!/usr/bin/env bash
# CI 用 (push-urgency.yml): 待機 (Doze) 中の端末に、急ぎ度 (Urgency) を変えた Web Push がいつ届くかを測る (#192、S-9、D-102)。
# 前提: emulator-start.sh で起動済み、localhost:3333 にサーバー (local-server)、配布版と確認用の APK はビルド済み。
#   ROUNDS     : 測る回の並び。「状態:急ぎ度」を空白で区切る。
#                状態は awake (画面を点けたまま・充電中) / idle (充電を外し・画面を切り・待機に入れる)。
#                急ぎ度は normal (サーバーと同じ) / high / none (Urgency ヘッダーを付けない)
#   IDLE_WAIT  : 待機のまま届くのを待つ秒。届かなければ待機を解いて、さらに WAKE_WAIT 秒待つ
#   AWAKE_WAIT : awake の回で待つ秒
# 測るだけで、届かなくても失敗にしない (それも結果)。失敗にするのは、準備 (ログイン・プッシュの有効化・宛先の登録・送信) ができなかったときだけ。
# 結果は CI のログの「URG-RESULT」の行。成果物は取り出せないので、手がかりもログに出す。
set -uo pipefail
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
ADB="$SDK/platform-tools/adb"
AAPT2=$(ls -d "$SDK"/build-tools/*/aapt2 | sort -V | tail -1)
APP_APK=${APP_APK:-app/build/outputs/apk/release/app-release.apk}
TEST_APK=$(ls e2e/build/outputs/apk/debug/*.apk | head -1)
APP_PKG=$("$AAPT2" dump packagename "$APP_APK")
TEST_PKG=$("$AAPT2" dump packagename "$TEST_APK")
BACKEND_DIR=${BACKEND_DIR:-$HOME/backend-run}
ROUNDS=${ROUNDS:-"awake:normal awake:high idle:normal idle:high idle:none idle:normal idle:high idle:none idle:normal idle:high"}
IDLE_WAIT=${IDLE_WAIT:-120}
WAKE_WAIT=${WAKE_WAIT:-90}
AWAKE_WAIT=${AWAKE_WAIT:-60}
OUT=push-urgency-out
mkdir -p "$OUT"
LOG="$OUT/logcat.txt"
ROWS="$OUT/rounds.tsv"
: > "$ROWS"

set -e
"$ADB" reverse tcp:3333 tcp:3333
"$ADB" install -r -t "$TEST_APK"
# 権限は付けずに入れる (準備のテストが、通知の権限の確認画面で許可する)
"$ADB" install -r "$APP_APK"
set +e
"$ADB" logcat -G 16M || echo "::warning::logcat の入れ物を大きくできなかった"
"$ADB" logcat -c || true
# 時刻を端末の時計の秒 (epoch) で読みたいので、その形式で流し続ける
"$ADB" logcat -v epoch > "$LOG" 2>&1 &
LOGCAT_PID=$!
trap 'kill $LOGCAT_PID 2>/dev/null || true' EXIT
sleep 1
mark() { "$ADB" shell log -t GiracleE2E "$1"; }
ash() { "$ADB" shell "$@" | tr -d '\r'; }
send() { (cd "$BACKEND_DIR" && bun run .push-urgency-send.ts "$@"); }
# $1 から後の行に $2 (正規表現) が出るまで、最長 $3 秒待つ
wait_line() {
  local end=$(( $(date +%s) + $3 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    tail -n +"$1" "$LOG" | grep -qE "$2" && return 0
    sleep 1
  done
  return 1
}
clues() {
  echo "::group::手がかり: プッシュ・待機・Play 開発者サービスの行"
  grep -E "GiracleE2E|GiraclePush|DeviceIdle|deviceidle|GCM|FCM|gcm|Missing registration id" "$LOG" | tail -n 300
  echo "::endgroup::"
}

# 1. 準備: ログインしてプッシュ通知を有効にする (確認用 APK の pushUrgencySetup)
mark "URG-SETUP start"
"$ADB" shell am instrument -w -e appPackage "$APP_PKG" -e server http://localhost:3333 -e pushUrgency setup \
  -e class com.giracle.e2e.ReleaseAppTest#pushUrgencySetup \
  "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$OUT/instrument-setup.txt"
if ! grep -q '^OK (' "$OUT/instrument-setup.txt" || ! grep -q "E2E-RESULT push_urgency_setup enabled=true" "$LOG"; then
  echo "::error::準備 (ログインとプッシュ通知の有効化、pushUrgencySetup) が通らなかった"
  clues
  exit 1
fi
# 2. 宛先がサーバーに登録されるのを待つ
cp .github/scripts/push-urgency-send.ts "$BACKEND_DIR/.push-urgency-send.ts"
ok=0
for _ in $(seq 30); do
  if send check > "$OUT/check.txt" 2>&1; then ok=1; break; fi
  sleep 2
done
cat "$OUT/check.txt"
if [ $ok = 0 ]; then echo "::error::アプリの宛先 (fcm.googleapis.com) がサーバーに登録されない"; clues; exit 1; fi

# 待機に入れる・解く。Android の説明「Doze とアプリ スタンバイ用に最適化する」の確かめ方 (battery unplug → deviceidle force-idle) に、
# 画面を切ることと、エミュレータで待機が無効になっている場合に備えて deviceidle enable を足す
"$ADB" shell dumpsys deviceidle enable all
enter_idle() {
  ash svc power stayon false
  ash dumpsys battery unplug
  ash input keyevent KEYCODE_SLEEP
  sleep 2
  ash dumpsys deviceidle force-idle deep
}
exit_idle() {
  ash dumpsys deviceidle unforce
  ash dumpsys battery reset
  ash input keyevent KEYCODE_WAKEUP
  ash svc power stayon true
}
idle_state() { echo "deep=$(ash dumpsys deviceidle get deep) light=$(ash dumpsys deviceidle get light) screen=$(ash dumpsys deviceidle get screen) charging=$(ash dumpsys deviceidle get charging)"; }
echo "::group::待機の設定 (dumpsys deviceidle の抜粋)"
ash dumpsys deviceidle | grep -E "mDeepEnabled|mLightEnabled|mState=|mLightState=|mForceIdle|mScreenOn|mCharging|idle_to=|light_idle_to=" | head -n 20
echo "::endgroup::"

# 3. 回ごとに送って、アプリが受け取るまで待つ
i=0
for r in $ROUNDS; do
  i=$((i + 1))
  cond=${r%%:*}
  urg=${r#*:}
  label="r${i}_${cond}_${urg}"
  echo "::group::$label"
  # アプリのプロセスが無い状態から送る (しばらく使っていない端末と同じ)。ホームに戻してから終わらせる
  ash input keyevent KEYCODE_WAKEUP
  ash input keyevent KEYCODE_HOME
  sleep 1
  ash am kill "$APP_PKG"
  sleep 2
  bucket=$(ash am get-standby-bucket "$APP_PKG")
  [ "$cond" = idle ] && enter_idle
  before=$(idle_state)
  from=$(( $(wc -l < "$LOG") + 1 ))
  mark "URG-SEND $label"
  out=$(send "$urg" "$label" "$i" 2>&1)
  rc=$?
  mark "URG-SENT $label"
  echo "送信: $out (終了コード $rc)"
  echo "送る直前: $before アプリの待機バケット=$bucket プロセス=$(ash pidof "$APP_PKG")"
  bytes=$(echo "$out" | grep -oE 'bytes=[0-9]+' | head -1 | cut -d= -f2)
  if [ $rc != 0 ] || [ -z "$bytes" ]; then
    echo "::warning::$label の送信が失敗した"
    [ "$cond" = idle ] && exit_idle
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$label" "$cond" "$urg" "-" "send_failed" "-" >> "$ROWS"
    echo "::endgroup::"
    continue
  fi
  re="GiraclePush *: message: decrypted=[a-z]+ bytes=${bytes}([^0-9]|$)"
  end_state="-"
  if [ "$cond" = idle ]; then
    if wait_line "$from" "$re" "$IDLE_WAIT"; then
      end_state=$(idle_state)
      echo "待機のまま届いた (届いた後の状態: $end_state)"
      exit_idle
    else
      end_state=$(idle_state)
      echo "待機のまま ${IDLE_WAIT} 秒届かない (そのときの状態: $end_state)。待機を解く"
      exit_idle
      mark "URG-WAKE $label"
      wait_line "$from" "$re" "$WAKE_WAIT" && echo "待機を解いた後に届いた" || echo "待機を解いて ${WAKE_WAIT} 秒たっても届かない"
    fi
  else
    wait_line "$from" "$re" "$AWAKE_WAIT" && echo "届いた" || echo "${AWAKE_WAIT} 秒届かない"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$label" "$cond" "$urg" "$bytes" "$before" "$end_state" >> "$ROWS"
  echo "::endgroup::"
  # 起きた直後の同期などが次の回に重ならないよう、少し置く
  sleep 10
done
# 遅れて届くものを拾うため、少し待ってから止める
sleep 30
mark "URG-END"
sleep 2
kill $LOGCAT_PID 2>/dev/null || true

# 4. まとめ。時刻はどれも端末の時計 (logcat の epoch)。
#    遅れ = 送信が FCM に受け付けられた後の印 (URG-SENT) から、アプリが受け取った行 (GiraclePush の message:) まで。
#    受け取った行の後の、同じプロセスの最初の「post notification」までも出す。待機を解いた回は、解いた印 (URG-WAKE) からの秒も出す
echo "::group::URG-RESULT (秒。送信が受け付けられてから、アプリが受け取るまで)"
awk -F'\t' -v logf="$LOG" '
  BEGIN {
    while ((getline line < logf) > 0) {
      split(line, f, " "); t = f[1] + 0; pid = f[2]
      if (line ~ /GiracleE2E.*URG-SENT /) { n = split(line, w, " "); sent[w[n]] = t }
      else if (line ~ /GiracleE2E.*URG-WAKE /) { n = split(line, w, " "); wake[w[n]] = t }
      else if (line ~ /GiraclePush *: message: /) {
        if (match(line, /bytes=[0-9]+/)) { b = substr(line, RSTART + 6, RLENGTH - 6); if (!(b in got)) { got[b] = t; gotpid[b] = pid } }
      } else if (line ~ /GiraclePush *: post notification/) { np++; pt[np] = t; pp[np] = pid }
    }
  }
  {
    label = $1; cond = $2; urg = $3; b = $4
    s = (label in sent) ? sent[label] : 0
    res = "URG-RESULT " label " state=" cond " urgency=" urg
    if (b == "-") { print res " send_failed"; next }
    if (b in got) {
      post = "-"
      for (k = 1; k <= np; k++) if (pp[k] == gotpid[b] && pt[k] >= got[b]) { post = sprintf("%.1f", pt[k] - s); break }
      res = res sprintf(" delay=%.1f post=%s", got[b] - s, post)
      if (label in wake) res = res sprintf(" after_wake=%.1f (待機を解いたのは送って %.1f 秒後)", got[b] - wake[label], wake[label] - s)
      else if (cond == "idle") res = res " (待機のまま届いた)"
    } else {
      res = res " delay=none (最後まで届かない)"
      if (label in wake) res = res sprintf(" 待機を解いたのは送って %.1f 秒後", wake[label] - s)
    }
    print res "  送る直前: " $5 "  待った後: " $6
  }
' "$ROWS"
echo "::endgroup::"
clues
exit 0
