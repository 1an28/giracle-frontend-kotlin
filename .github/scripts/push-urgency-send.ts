// CI 用 (push-urgency.sh から呼ぶ): アプリが登録した宛先へ、急ぎ度 (Urgency) を指定して Web Push を 1 通送る (#192、S-9、D-102)。
// サーバー (giracle-backend) は変えずに、サーバーと同じ鍵・同じ宛先・同じライブラリ (web-push) で送る。
// ローカルのサーバーの作業用コピー (BACKEND_DIR) に置いて、そこで `bun run` する (web-push と .env の VAPID 鍵・DB をそのまま使うため)。
//
//   bun run push-urgency-send.ts check                 登録された宛先があるかを見る (無ければ終了コード 2)
//   bun run push-urgency-send.ts <urgency> <label> <n>  1 通送る。urgency は normal / high / none (Urgency ヘッダーを付けない)。
//                                                     中身の長さを 300 + n バイトにそろえ、アプリのログの bytes= でどの回か分かるようにする
//
// サーバーの送り方 (src/Utils/SendPushNotification.ts) は sendNotification をオプション無しで呼ぶ。
// web-push はそのとき Urgency: normal・TTL 4 週間を付ける (web-push 3.6.7 の web-push-lib.js で確かめた)。
import webpush from "web-push";
import { Database } from "bun:sqlite";

const [mode, label, nArg] = process.argv.slice(2);
const db = new Database((process.env.DATABASE_URL || "file:./dev.db").replace(/^file:/, ""));
// 組み込みの FCM 配信 (D-019) の宛先。e2e の準備で登録した、いちばん新しいもの
const row = db
  .query(
    "SELECT token, keys FROM NotificationDevice WHERE platform = 'web' AND token LIKE 'https://fcm.googleapis.com/%' ORDER BY id DESC LIMIT 1",
  )
  .get() as { token: string; keys: string | null } | null;
const count = (db.query("SELECT count(*) AS c FROM NotificationDevice").get() as { c: number }).c;
if (!row || !row.keys) {
  console.log(`no fcm device (devices=${count})`);
  process.exit(2);
}
if (mode === "check") {
  console.log(`fcm device found (devices=${count}) endpoint=${row.token.slice(0, 40)}...`);
  process.exit(0);
}
if (!["normal", "high", "none"].includes(mode) || !label) {
  console.error("usage: push-urgency-send.ts <normal|high|none> <label> <n>");
  process.exit(64);
}
const keys = JSON.parse(row.keys) as { p256dh: string; auth: string };
webpush.setVapidDetails(
  process.env.VAPID_SUBJECT ?? "mailto:admin@example.com",
  process.env.VAPID_PUBLIC_KEY ?? "",
  process.env.VAPID_PRIVATE_KEY ?? "",
);

// サーバーの PushPayload と同じ形。data は付けない (アプリが通知を出す前にメッセージを取りに行かないように)
const title = "測定 さんからのメンション";
const target = 300 + Number(nArg ?? 0);
const base = JSON.stringify({ title, body: label, tag: label });
const body = label + ".".repeat(Math.max(0, target - Buffer.byteLength(base)));
const payload = JSON.stringify({ title, body, tag: label });
const bytes = Buffer.byteLength(payload);

const d = webpush.generateRequestDetails(
  { endpoint: row.token, keys: { p256dh: keys.p256dh, auth: keys.auth } },
  payload,
  mode === "none" ? {} : { urgency: mode as "normal" | "high" },
);
const headers = d.headers as Record<string, string | number>;
if (mode === "none") delete headers.Urgency;
const t0 = Date.now();
const res = await fetch(d.endpoint, {
  method: d.method,
  headers: Object.fromEntries(Object.entries(headers).map(([k, v]) => [k, String(v)])),
  body: d.body as Buffer,
});
const text = await res.text();
console.log(
  `status=${res.status} urgency=${headers.Urgency ?? "(none)"} ttl=${headers.TTL} bytes=${bytes} ms=${Date.now() - t0}` +
    (res.status >= 300 ? ` response=${text.slice(0, 200)}` : ""),
);
process.exit(res.status >= 200 && res.status < 300 ? 0 : 1);
