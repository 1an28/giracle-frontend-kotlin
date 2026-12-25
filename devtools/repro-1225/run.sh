#!/bin/bash
# 使い方: run.sh <members|channel|combo|warm> [めくる間隔 ms]
# 前提: ~/backend-run に backend の写し (dev.db に admin/password123)、~/web-run に Web 版の写し。
#   初回だけ: cd ~/backend-run && bun <ここ>/seed.ts && bun <ここ>/photos.ts (100 人・600 件・写真 60 枚。パスは /root 決め打ち)
# 注意: 自分が起動した backend (bun run src/index.ts) を止めて、回数制限ありで起動し直す。
here=$(cd "$(dirname "$0")" && pwd)
pkill -f '^bun run src/index.ts'; while pgrep -f '^bun run src/index.ts' >/dev/null; do sleep 0.2; done
# 前の回で IP が遮断されていたら消す (起動し直しても残るため)
(cd ~/backend-run && bun -e "import {Database} from 'bun:sqlite'; new Database('/root/backend-run/dev.db').run('delete from BlockedIPAddress')"
 RATE_LIMIT_ENABLED=true setsid nohup bun run src/index.ts > ~/backend-limit.log 2>&1 &)
curl -s -o /dev/null localhost:3333 || (cd ~/web-run && setsid nohup npx vite --port 3333 --strictPort --host > ~/web.log 2>&1 &)
for i in $(seq 40); do curl -sf -o /dev/null localhost:3333/api/server/config && break; sleep 0.5; done
cd "$here/../.." && GIRACLE_TEST_SERVER=http://localhost:3333 PROBE_GAP=${2:-700} timeout 200 ./gradlew :app:testDebugUnitTest --rerun --tests "*ZzProbeTest.$1" -i 2>&1 | grep -E '  PROBE|FAILED|^e: |BUILD'
cd ~/backend-run && bun "$here/count.ts" | tail -3   # 回ごとの、最初の 401 までの件数と内訳
