# 調べたことの記録

調べたことを、セッションをまたいで積み上げる場所 (CLAUDE.md の「進め方」)。PR にならなくても成果として扱う。
調べる対象は一覧にしない。各項目に「どこから入ったか (疑った当たり前・きっかけ)」を書く。
そこから作業や相談が生まれたら、Issue の番号を添える。確かめたことと推測は分けて書く。

## 2026-11-13

### Web 版・backend の未着手の Issue
- 入り口: 「Web 版と同等」を目指すなら、Web 版がこれから何をするかも見ておくべきでは
- 確かめたこと: Web 版 (giracle-frontend-solid) の未着手の Issue は、チャンネルのフォルダ分け #237・通話 #224・
  レート制限の管理画面 #204・サーバー名をタブ名に #202・入力のプレビュー #138・オンライン一覧の取得の改善 #239。backend は 0 件
- 推測: フォルダ分けと通話はサーバー側の変更を伴う。Web 版に入ったら、アプリも合わせる

### 送ったものは見えるべきか (自分の送信のあとの位置)
- 入り口: 「送った返信は画面に見える」は当たり前と思っていた。よく使う作業 (D-046) の「返す」を決めるときに、
  このアプリでは読んでいる途中で返すと、送った返信が画面の外 (一番下) に出て見えないことに気づいた (ChannelScreen は最下部にいるときだけ追従する)
- 確かめたこと: Element X Android (`develop` の `TimelineView.kt`) は、新しい出来事が自分のもの (`NewEventState.FromMe`) なら、
  読んでいる位置に関係なく一番下へ送る (`scrollToBottom(force = true)`。11 項目より離れていれば一気に、近ければ動かして)。
  他人のものは、下から 3 項目以内にいてライブのときだけ追従し、そうでなければ「最下部へ」のボタンに未読の印を付ける
- 推測: 自分が送ったものが見えないと、送れたかどうかを確かめるために、もう一度スクロールする手間が生まれる (P-3)。e2e の `reply` で見えるかを記録して確かめる
- e2e の reply で、判定を直した後 4 回とも返信が見えないことを確かめた (#57)。直す作業は #58
- 直した (D-051)。送れたら、そのメッセージが一覧に載るのを待ってから送る。最新側を読み込んでいなければ読み込み直す

### 自分の送信で一番下へ送るのを、嫌がる人はいないか
- 入り口: D-051 で「自分が送ったら一番下へ」を当たり前として直した。逆の意見が無いかを疑った
- 確かめたこと (検索結果の見出しと要約まで。原文は開いていない): 「送ると一番下へ飛んで、読んでいた位置を失う」という不満は、
  主に AI のチャット (Cursor・VS Code の拡張など) で出ている。そこでは長い答えが流れ込むのを読みながら、上の方も読み返すため
  - 2026-11-14 に原文で確かめた (#69): Cursor のフォーラムの要望 (https://forum.cursor.com/t/165924、2026-07) は
    「スレッドを開き直すと一番下へ送られ、長い答えの終わりに着くので、始まりを探して戻る必要がある」。困っているのは長い答えの始まりを探すことで、上の推測と合う
- 確かめたこと: MUI の Chat の説明 (mui.com) は、この環境から開けなかった (ネットワークの設定)。検索の要約では「自分の送信では常に送り、他は下から離れていれば止める」
  - 2026-11-14 に原文で確かめた (#69): 「Messages」(https://mui.com/x/react-chat/basics/messages/) は「利用者が新しいメッセージを送ったとき、
    相手の新しいメッセージが届いたとき、流し込みの間に、一覧は自動で一番下へ送る」。「Performance」のページは「新しいメッセージが届いたら、
    すでに下の近くにいれば一番下へ送る。上へ戻ったら一番下へのボタンを出す」。下からの距離の既定は 150px。
    自分の送信は条件を付けずに書かれているが、「位置に関係なく必ず」とまでは書いていない。要約は大筋で合っていた
- 推測: 人どうしのチャットで送るのは短い文で、送れたかを見たい。AI のチャットとは、送った後に見たいものが違う。
  ただ「返信を書く間、元のメッセージを見ていたい」はあり得る。送った後に元の位置へ戻す手段 (返信の引用を押すと元へ飛ぶ) はもうある

### Firebase Test Lab を無料のまま使えるか (D-048)
- 入り口: 「実機での速さは測れない」(D-045) を当たり前にしていた。持ち主との相談で、無料の実機の枠があると分かった
- 確かめたこと (gcloud 570.0.0 の `gcloud firebase test android run --help`): 実機の上限 45 分。結果の既定のバケットは無料で、
  使う主体に roles/editor が要る。自分のバケット (`--results-bucket`) は支払いの設定が要る。
  android/performance-samples の Test Lab のワークフロー (原文): Macrobenchmark の結果を `/sdcard/Download` に出して取り出している
- 要約で読んだこと (firebase.google.com・docs.cloud.google.com は開けなかった): Spark は実機 1 日 5 回・仮想 10 回で、支払い情報なしで使える。
  Cloud Storage for Firebase は 2026-02 から Blaze が必要。Test Lab は 2027-09-30 に終わり、後継 (Developer Device Platform) は支払いの設定が要る
  - 2026-11-14 にすべて原文で確かめ、合っていた (#69。出典と細部は D-048 の「原文で確かめたこと」)。Cloud Storage の要件は 2026-02-03 から
- 推測: 支払い方法を登録しない限り、請求は起きない。Test Lab の終わりが本当なら、実機で測れるのは 2027-09 まで
- 気づいたこと: Test Lab の端末は CI のランナーのサーバーに届かない。これまでの計測 (エミュレータ) は「同じ機械の中にサーバーがある」前提に頼っていた

### 送信待ちの「届いていたか」の判定は正しいか (#66)
- 入り口: D-029 の弱点は「別の端末から同じ本文を続けて送ったとき」と書かれていた。弱点はそれだけか、を疑った
- 確かめたこと (コードを読んだ): `Outbox.alreadyDelivered` は送信者・本文・時刻 (最初に送ろうとした時刻 - 2 分以降) だけを比べ、添付と返信先を見ない。
  本文なしで画像を送ると本文は `""` なので、2 分以内に送った別の画像と一致し、送られずに消えうる。
  backend (`87be860`) の `message.service.ts` の Send (566 行目付近) は、添付のファイルが「自分がこのチャンネルへアップロードした未添付のもの」かを検証するので、
  添付付きはファイルの ID で確実に判定できる
- 推測: 画像だけの送信は、電波の悪い場所 (外出先で写真を送る) で起きやすい

### 保存の書き込みが重ならないか (#67)
- 入り口: 「一時ファイルに書いてから名前を変えれば壊れない」を当たり前にしていた
- 確かめたこと (コードを読んだ): 一時ファイルの名前が固定で、書き込みを排他していない。送信待ちは入力欄 (メインスレッド)・通知からの返信・送り直しの 3 か所から書く。
  名前を変える方式は「途中で落ちても壊れない」は守るが、「2 つが同時に書く」は守らない

### この開発環境は本当に制限なしか
- 入り口: D-053 で「ネットワークを制限なしにした」とあったのに、firebase.google.com が止められた
- 確かめたこと (環境の設定を読む道具 `get_environment` で): このセッションの環境は「Default」(制限あり。curl も CONNECT 403)。制限なしは別の環境「giracle-frontend-android」。
  セッションをどの環境で始めたかで、開けるサイトが変わる
- Test Lab の終了: 検索結果に出た公式ページ (firebase.google.com/docs/test-lab/migrate) の見出しが
  「Firebase Test Lab is deprecated and will be fully shut down on September 30, 2027」。このセッションでは本文を開けなかった。#69 (#78) が原文で確かめた (下の項)
## 2026-11-14

### 「回線がつながった」の知らせは、サーバーに届くことを意味するか (#82)
- 入り口: 「回線が戻ったら (`onAvailable`) やり直せば足りる」を当たり前にしていた。知らせの意味を原文で確かめた
- 確かめたこと: Android の `ConnectivityManager.NetworkCallback` の資料 (developer.android.com、2026-11-14) では、`onAvailable` は
  "Called when the framework connects and has declared a new network ready for use." で、インターネットに届くこと (検証済み) は書いていない。
  Android 8 以降は直後に `onCapabilitiesChanged` が必ず呼ばれる、とある (能力の変化はそちらで見る)
- 確かめたこと: Element X Android は、起動時に圏外でも最初の同期を一度試し、そのあと回線の状態を見続けて同期を始め直す (#82 のコメント。原文で確かめた)
- 判断したこと: 回線の知らせだけに頼らず、WebSocket がつながったとき・前面に戻ったときにもやり直す (D-057)。
  レビュー役が、読み込みの最中に来たきっかけを捨てると、回線が戻った直後の読み込みが失敗したときに次のきっかけが来ない、と見つけた
- 確かめていないこと: 実機で、`onAvailable` の直後の通信がどのくらい失敗するか (エミュレータの機内モードの入り切りでしか測っていない)

### 要約で読んだ出典を、原文で読み直す (#69)
- 入り口: 「検索の要約で読んだものも、大筋は合っているだろう」を当たり前にしていた。D-053 でネットワークを制限なしにしたので、原文で確かめ直した
- 確かめたこと: 原文と違っていたのは 3 か所。直した先は UI_PRINCIPLES.md の 2・3 章と出典、D-045・D-046・D-048
  - **Discord のタブ**: 「試験中の声を受けて、サーバーと DM を別のタブに戻した」は逆だった。2023-12 の刷新で別のタブに分け、
    2024-05 に「スマホとデスクトップで配置が違い、頭の中で切り替えにくい」という声を受けて一つに戻した。反発の中身には配置そのものがあった
    (遅さが中身だったことは、開けない掲示板の要約でしか読めていない)
  - Hoober の「端 9mm」: 原文は「中央 7mm から隅 12mm」で、9〜10mm は端に沿って置く行の高さの勧め
  - Nielsen への批判: 「Miller が言ったという引き方は誤り」ではなく、「数値は実験で確かめたものではない」(Dubuc 2018)
- 確かめたこと: 原文を読み直した自分も、2 か所を読み違えて書き、レビュー役が原文と照らして見つけた。
  Apple の 44×44pt を「最小」と書いた (HIG の表では既定。最小は 28×28pt)。Hoober の 2017 年の書き直しの要約を「違っていた」と直した (要約の方が合っていた)。
  ほかに、Hoober 2013 の 49%・36%・15% は 1,333 件全体ではなく、画面に触れていた 780 人の割合だった (前からの記述。直した)
- 確かめたこと: Test Lab の終了日・Spark の枠・後継の料金は合っていた。後継の Developer Device Platform は支払いの設定が必須で、無料の枠の記載は無い
- 開けなかったもの: viget.com・venturebeat.com (ボットの確認の画面)。ブラウザで通そうとしたら、開発環境の自動の判定で止められたので、それ以上はしていない。
  support.discord.com・Reddit (403)、web.archive.org (接続が切れる)。これらは「(要約)」のまま残した
- 推測: 要約は数値をおおむね正しく運ぶが、**経緯の向き (分けた・戻した) や、誰が何を批判したか** を取り違えやすい。
  今後、要約で読んだものを根拠にするときは、向きと主語を特に疑う

### 読み直す途中で見つけたこと (外から視野を広げたもの)
- 入り口: 原文を読むついでに、その周りのページも見た
- 確かめたこと: Discord が 2024-05 にタブを戻した理由は「スマホとデスクトップで、大事な人と場所が違う場所にある」こと。
  Giracle も Web 版とアプリを行き来する人がいる (推測。頻度のデータは無い)。UI_PRINCIPLES.md 0 章の「今の配置を守ることに価値を置かない」と、
  Web 版と配置を揃える価値がぶつかる。前提は持ち主との相談で決めたので、ここでは変えずに Issue にした (#77)
- 確かめたこと: 遅れに気づく境目は人で違い、マウスの操作の実験 (20 人) では 34〜137ms、平均 65ms (Forch ほか 2017。Dubuc 2018 の引用で読み、論文の原文は開いていない)。
  ゲームをよくする人ほど低い。100ms は「誰にとっても瞬時」の線ではない
  - 推測: e2e の時間 (UI_PRINCIPLES.md 9 章) を 100ms と比べて「十分」とする判断は控えめにする。今は前との比較だけに使っているので、変えることは無い
- 確かめたこと: Church & de Oliveira 2013 は、WhatsApp の利点 (費用・つながりの感覚・すぐ届く) と同時に、
  「SMS の方が確実で、届いたことが保証される」と見られていたと書く (原文の 6 節「Reliability & Guarantee」)。
  - 推測: 「送れたかどうかが分かること」は、すぐ届くことと並ぶ価値。送信待ち (D-029) や送ったものを見せる (D-051) の方向と合う。
    送信中・送れた・失敗の印を一覧で区別できるかは、今の画面で確かめていない
- 確かめたこと: Discord の 2023 年の刷新は、最近のメッセージを 700 のチャンネル・DM ぶん手元に置き、切り替えを速くしたとする。
  2024-05 には、すべらせて返信を、すべらせてメンバー一覧に戻す予定とした (返信は設定で残す予定)。
  - 推測: すべらせる操作は 1 つの方向に 1 つしか割り当てられず、取り合いになる。このアプリの「すべらせて返信」(e2e の reply で使っている) を変えるときは、この取り合いを考える


### 人が使うアプリにとって、1.0 は何を意味するか (D-061)
- 入り口: 1.0.0 の目標を持ち主と相談した。最初は「1.0 = 互換を約束する」を当たり前にしていたが、根拠の SemVer・Pantheon・Typst は
  どれも他のプログラムが頼る部品 (公開 API・ライブラリ・言語) の話で、人が使うアプリに当てはまるかを確かめていなかった (持ち主に疑うよう言われて気づいた)
- 確かめたこと (原文、2026-11-14):
  - SemVer の FAQ: 本番で使われている・頼られている API がある・後方互換を気にしているなら 1.0.0 にすべき。Pantheon: stable は finished ではない (どちらもライブラリ向け)
  - Runway: 自動更新のため「多くの利用者にとって版番号は見えないものになった」。Photoroom: 版番号はサポート・古い版を断る仕組みなど作る側のために使う。
    どちらもストアの自動更新が前提。このアプリは GitHub の Releases から利用者が自分で入れ直す (README) ので、版番号は利用者に見えている
  - SimpMusic (個人の Android アプリ): 1.0 にしたのは出来ではなく在り方の変化 (Android 専用 → 複数の OS) のため。「最終地点ではなく土台」
  - NewPipe: 0.29 まで 0.x のまま。1.0 にしない理由は見つからなかった
  - Element X (element.io): 2023-09 の Ignition は「管理者と早く試す人向け」「まだ今の Element アプリの完全な代わりではない」とし、
    "we'll obviously aim for a production ready 1.0 as soon as possible" と書いた。2024-10 の deep dive は番号を使わず
    "The Matrix Conference saw the official launch of Element X!"、"the mobile app that almost all Element users should be using"、
    "ready for primetime" と書いた。1.0 (正式な公開) を「本番で使える・皆が使うべきもの」として扱っている
  - Pantheon の記事は題名が「… for Libraries using SemVer」で、ライブラリ向け
- 要約だけで読んだもの (判断には使っていない): Rocket.Chat 1.0 は「思い描いた機能が揃った最初の版」、Mattermost 1.0 は「Slack と互換・セルフホストできる」
- 推測: 人が使うアプリでは 1.0 に共通の意味は無く、各アプリが決めている (例は少なく、偏っているかもしれない)。
  このアプリでは版番号が見えるので、0.x は「試作」と読まれている可能性がある (利用者の受け取り方は確かめていない)
- 出典: semver.org、pantheon.io「Don't Fear the 1.0」、runway.team「how-why-mobile-app-versioning」、photoroom.com「year-week-iteration」、
  simpmusic.org「why-i-changed-the-version-from-v0-to-v1」、newpipe.net (0.27.6 の告知)、element.io (Ignition・deep dive)。原文はすべて 2026-11-14 に読んだ

### 圏外の後に通信が固まるのは、このアプリだけか (#101)
- 入り口: #101 で「圏外の間に始めた WebSocket の試みが固まった」と推測したまま直した (D-064)。固まり方は OkHttp や Android でよく知られたものか、自分の作りの問題かを疑った
- 確かめたこと (原文を読んだ):
  - OkHttp の Issue #3278 (https://github.com/square/okhttp/issues/3278、「Network calls hang after coming back online after being offline」)。
    機内モードなどで圏外になり、つながり直した後に通信が固まる・時間切れになる報告が、主に Android のエミュレータで、一部は実機でも集まっている。
    保守者は「Android のエミュレータのネットワークは混乱していて、きれいには直せない」とし、OkHttp の外の問題と見ている。
    保守者は「Android の回線の変化を購読する」やり方に、踏み込みたくなかった方法として触れている (対策として勧めたのではない。OkHttp では実装していない)。2025-08 にライブラリの直し無しで閉じられた
  - 同じ Issue で挙がった回避: 圏外の前の接続が使い回しの溜まり (connection pool) に残って古くなり、それを使うと固まる。
    つながり直した直後に 2 秒ほど置く、HTTP/1.1 に限る、時間の上限を付ける、などが報告されている (どれも一部の人に効いた、という報告)
  - OkHttp の Issue #5328 (Pixel 3 の機内モードで connectTimeout が効かない) は、VPN が手元の代理として接続を受けていたのが原因だった。今回とは別
- 合う点と合わない点 (推測を含む):
  - 合う: どちらもエミュレータで、圏外からつながり直した後に固まる
  - 合わない: #3278 で挙がった仕組みは「圏外の前の古い接続を使い回しの溜まりから使う」こと。#101 では HTTP の読み込みは回線の復帰で成功しており、
    固まったのは圏外の間に新しく始めた WebSocket の試み (新しい試みは溜まりの古い接続を使わないはず。OkHttp の作りからの推測)。同じ仕組みとは言えない
  - D-064 (回線の復帰で固まった試みを捨てる・見張り) は、保守者が触れた「回線の変化を購読する」やり方を、アプリの側でしたものに当たる
- 残りの隙間 (推測): 回線が戻ったときに、HTTP の使い回しの溜まりを空にしていない。圏外の前の古い接続を HTTP の取得が使うと、#3278 と同じ形で固まりうる。
  e2e で HTTP の取得が固まった記録はまだ無い。次に起きたら、`connectionPool.evictAll()` を回線の復帰で呼ぶかを考える (ROADMAP に置く)

## 2026-11-15

### Flutter 版にあって、このアプリに無いものはあるか
- 入り口: 持ち主に「最低ラインに Flutter 版も入れるとよさそう」と言われ、Flutter 版を一度も機能の比べに入れていなかったと気づいた
- 確かめたこと (giracle-frontend-flutter `db71cb6`、0.1.0-alpha.1 を読んだ): 画面はログイン・ホーム・チャンネル・チャンネル一覧・通知・検索・オンライン・プロフィール編集・設定 (名前・サーバー URL・ログアウト) と、
  プロフィールの表示。絵文字のショートコード (`emojibase`) は、リアクションのコードを絵文字に変えるのに使っており、このアプリも同じことをしている (`Emojis.kt`)
- 推測: 今の Flutter 版は、このアプリの機能の一部に当たる。このアプリに無い機能は見つからなかった。版が上がったら見直す (ROADMAP の「定期的に見るもの」)

### 世界的に良いとされるチャットアプリは、どれか
- 入り口: 持ち主に「世界的に良いとされてるチャットアプリと比較するのはよさそう」「ユーザーの数は気にしなくて良い」と言われた
- 確かめたこと (検索結果の要約まで。原文は開いていない): 2026 年の「おすすめ」のまとめ記事は、WhatsApp (多く使われている)・Signal (秘匿)・Telegram (機能・大きいファイル)・Discord (コミュニティ) を挙げる。
  要約で見る限り、多くはアフィリエイト型のまとめや開発会社の宣伝で、同期の速さ・通知の確かさ・送信の手応えを比べたものは見当たらなかった (原文は未読)
- 判断 (D-072): 順位で選ばない。比べたい点ごとに、その点で評価されているアプリの公式の説明・設計の資料を読んで比べる

### 通知は、待機中の端末にも遅れずに届くか
- 入り口: 作業の選び方を「利用者が感じることが良くなるか」に変えた (D-069・D-070)。通知に気づけるかは利用者に直結するのに、届く速さを一度も疑っていなかった
- 確かめたこと:
  - backend (`87be860`) の `src/Utils/SendPushNotification.ts` は `webpush.sendNotification(subscription, payload)` をオプション無しで呼ぶ。`web-push` の README では Urgency の既定は `normal`、TTL は 4 週間
  - RFC 8030 の 5.3 (https://www.rfc-editor.org/rfc/rfc8030#section-5.3): `normal` は電源にも Wi-Fi にもつながっていない端末にも届けてよい急ぎ度で、例はチャットやカレンダー。Urgency が無ければ `normal`
  - FCM の公式の説明 (https://firebase.google.com/docs/cloud-messaging/android/message-priority): 優先度 normal は、Doze のとき抜けるまで遅れうる。high は待機中でもすぐ届けようとする。
    high のメッセージで利用者に見える通知を出さないと、normal に格下げされうる (同じ説明の「Deprioritization of high priority FCM on Android」)
  - このアプリは、配信アプリが無ければ組み込みの FCM 配信 (UnifiedPush の embedded FCM distributor) で Web Push を受ける (PushRegistrar.kt)
- 確かめていないこと: FCM が Web Push の Urgency を優先度にどう写すか。公式の説明は見つからず、開発者の報告 (GitHub の Issue・PR。例: arteeh/uniichat #70) では、Urgency を付けないと normal 扱いで、待機中に遅れるという
- 推測: 端末が待機中だと、メンションや返信の通知が数分から次の保守の時間まで遅れる場合がありうる。本番で起きているかは分からない (実機・本番の確認は持ち主の手が要るので前提にしない、D-024)
- 次: サーバー側の選択肢を SERVER_CHANGES.md の S-9 に書いた。アプリ側だけでできることは見つかっていない (急ぎ度は送る側が決める)

### 使っている途中で接続が切れたことを、チャンネルの画面でどう見せるか
- 入り口: ROADMAP の「P-2 の続き」。今はホームの 1 行にしか出ず、チャンネルを読んでいる人は新着が止まったことに気づけない。
  「切れたらすぐ出す」のが正直だと思っていたが、すぐ出すと前面に戻るたびのつなぎ直しでちらつくのでは、と疑った
- 確かめたこと (公開されているコードを読んだ。2026-11-15 の既定の枝):
  - Telegram Android (DrKLO/Telegram の `ChatAvatarContainer.java`): チャットの画面では、上の帯の題名の下の行 (相手の状態などを出す行) を、
    接続の状態で `Waiting for network...`・`Connecting...`・`Updating...`・`Connecting to proxy` に差し替え、戻ったら元の行に戻す (`strings.xml` の文言)。
    一覧の場所を取らない形。出すまでに待つかは、この画面のコードからは読み取れなかった (接続の層の側は読んでいない)
  - Element (element-web の `apps/web/src/viewmodels/room/RoomStatusBar.ts`): ルームの画面の下に「Connectivity to the server has been lost.」
    「Sent messages will be stored until your connection has returned.」を出す。出すのは同期の状態が `Error` のときだけ。
    matrix-js-sdk の `sync.ts` は、同期の失敗が `FAILED_SYNC_ERROR_THRESHOLD` (3) 回続くまで `Reconnecting` に留め、`Error` にしない。
    つまり、1 回の失敗ではすぐに出さない
- 推測: 「短い切れ目では出さない」「出すなら読む場所を奪わない」の 2 つは、良いとされるアプリで共通している。
  Slack は公式のヘルプに灰色の帯で WebSocket の問題を出すと書く (検索結果の要約まで。原文は読んでいない)
- 次: D-073 で、チャンネルの題名の下の行に、3 秒続いたら出す形にした

## 2026-11-21

### 上流の更新で、アプリが壊れるところ・合わせるところはあるか
- 入り口: ROADMAP の「定期的に見るもの」。前に見てから 1 週間たっていた
- 確かめたこと: backend は `87be860` → `dd67d26`。c413659 (#180) で、管理者 (manageServer) 向けに `DELETE /server/delete-old-files` (body `deleteOlderThan`、応答 `data.hasMoreFiles`) が増え、
  添付の行に `createdAt` が足された。消すのはファイルと添付の行の両方で、WebSocket での知らせは無い (`messageFileAttached.query.ts` を読んだ)。
  dd67d26 (#181) は 1 メッセージの URL プレビューを先頭 10 件までにした。Web 版 `c34d0cc` はモック環境とパッケージの更新だけ。Flutter 版は `db71cb6` のまま
- 確かめたこと: アプリの JSON の読み方は余計なキーを無視する (`Http.kt` の `ignoreUnknownKeys = true`)。CI は毎回 backend の最新を使う (D-016) ので、`dd67d26` の後の main の live-test・e2e (2026-11-20) が通っている
- 次: 古い添付の削除を、サーバー管理画面に入れる (子セッションに渡した)

### 画像が読み込めなかったとき、良いアプリと読み込みの部品はどうしているか
- 入り口: 上の「古い添付が消える」から、消えた画像をアプリがどう出すかを見て、失敗したときの表示が無いと気づいた (#129)
- 確かめたこと: Coil は回線が戻っても要求を出し直さない。このアプリが使う Coil 3.6.3 のソースを読んだ。回線の状態は要求を出すときに `ConnectivityChecker.isOnline()` で 1 回見るだけで
  (`NetworkFetcher.kt` の `newRequest`)、回線の変化を見張る仕組み (`NetworkCallback`) はどこにも無い。出し直しの手段は `AsyncImagePainter.restart()` (手で呼ぶもの) だけ
- (又聞き) coil-kt/coil #132 (2019 年から開いたまま) で、作者が「回線が戻っても要求を出し直さない」(2019-09-30)、
  「足さない方に傾いている。使う側が回線の見張りを置き、`AsyncImagePainter.restart` か要求の値を変えて出し直せる」(2025-08-11) と書いている、とページを読ませたエージェントが報告した。
  issue の原文は自分では読んでいない (この環境から GitHub の他のリポジトリの issue を取れない)
- 確かめたこと: Coil の Compose の説明 (coil-kt.github.io/coil/compose/) には、`error` を渡さないときに何が出るかは書いていない
- 確かめられなかったこと: Signal・Telegram が失敗した画像をどう出すか。検索では古い不具合の報告 (Signal の MMS の「tap to retry」、2017〜2018 年) しか出ず、今の版の動きは分からない。
  アプリのコードを読めば分かる見込み (次に #129 を直すときに読む)
- 推測: 失敗の印と、押して出し直す・回線が戻ったら出し直すは、アプリ側で作る必要がある

### 良いとされるアプリは、取れなかった添付をどう出すか (#129)
- 入り口: 上の Coil の調べものの続き。検索では Signal・Telegram の今の動きが分からなかったので、Signal のソースを読んだ
- 確かめたこと (Signal-Android `8959dc6`、2026-11-20 の main を読んだ): 添付の取得の状態ごとに、画像の上の操作を変えている
  (`components/transfercontrols/TransferControls.kt`)。取得に失敗した (`TRANSFER_PROGRESS_FAILED`) ものは「RETRY_DOWNLOADING」で、
  矢印のアイコンと隅に「Retry」(`NetworkFailure__retry`) を出し、押すと取り直す (`TransferControlsContent.kt`)。
  もう取れないもの (`TRANSFER_PROGRESS_PERMANENT_FAILURE`) には、操作の部品そのものを出さない (呼び出し側の `components/ThumbnailView.java` の `controlsNeeded` が外す)
- 確かめたこと: Giracle の backend は、添付の行が無いファイルに 404 "File not found" を返す (`message.service.ts` の GetFile)
- 推測: 「取り直せる失敗」と「もう取れない」を分けて出すのが、このアプリでも合う。#129 の子セッションにこの方針で渡した

### Element X は、何が揃ってから利用者を新しいアプリへ移すつもりか (D-075)
- 入り口: ROADMAP の「1.0 を出す条件を世の中の例から決める」。D-061 で読んだ Element X の続きで、正式な公開の前後に何を条件にしたかを見た
- 確かめたこと (element.io「Element X and Pro updates; a glimpse into the future」、2025 の Matrix Conference の後の記事。2026-11-21 に原文を読んだ):
  速さと新しい体験のために「excellent but incomplete」のまま出し、旧アプリ (Element Classic と改名) を残した。
  Spaces と Threads を「both being blockers preventing active user migration」とした。これからの予定として、機能が揃い (「soon Element X will have parity」)、
  同じ端末で旧アプリを使っている人が Element X にサインインするときの端末の確認を簡単にした後に、移行を呼びかけ、旧アプリの終了日を告げる、と書いている。
  記事の時点では移行は済んでおらず、実際に移したかはこの記事からは分からない
- 推測: このアプリに当てはまるのは「多くの人が頼る機能が揃っていること」と、移る人の手間や失うものを減らすこと (端末の確認の段階)。Element X は旧アプリの置き換えで、このアプリは Web 版と並んで使われる点が違う。
  安定の基準 (落ちる率など) があったかは、この記事からは分からない
- 次: D-075 で 1.0 の条件を仮に決めた。安定と更新の条件は、Element X からではなく自分の判断として分けて書いた

## 2026-11-25

### クラウドの作業場所で部品を毎回取りに行くのは普通か (Maven Central・環境の保存・ミラー)
- 入り口: 振り返りで持ち主が「ほかの Android 個人開発者はどうしているのか」「毎回取りに行くのはクラウド特有か」と疑った。私は「作業場所に物を置いておく方法は無い」と思い込んでいた
- 確かめたこと (本文を読んだ):
  - Claude Code のクラウド環境は、準備の手順が約 5 分以内に終わると作業場所の中身を保存し、次の会話はそこから始まる。約 7 日・手順や許可ホストの変更で作り直し
    ([cloud-environments](https://code.claude.com/docs/en/cloud-environments))。思い込みは誤りだった
  - OpenAI Codex のクラウド環境も、準備の手順の後の状態を最大 12 時間保存する ([Codex cloud environments](https://developers.openai.com/codex/cloud/environments))
  - Sonatype: 429 は最も多く使う数 % に絞って当てている。問題は個人や小さなチームではなく産業規模の使い方。使い捨ての環境から同じ物を何度も取ることを減らしてほしい。
    やり直すほど悪くなり、締め出しは最長 30 日まで伸びうる。共有の出口は 1 つの大口として数えられ、まず出口の提供元に相談するよう勧めている
    ([429](https://central.sonatype.org/faq/429-error/)・[共有の出口](https://central.sonatype.org/faq/429-shared-egress/))
  - Google のミラー: 正式なサービスではない。米州向けは 1 日 12 回写す。2017 年に一度更新が止まった ([ミラーのページ](https://maven-central.storage.googleapis.com/index.html))。
    2015 年に Maven の創始者が置き、Google の技術者がブログで紹介 ([Google Cloud Blog](https://cloudplatform.googleblog.com/2015/11/faster-builds-for-Java-developers-with-Maven-Central-mirror.html))
  - 自分で試した: Coil の部品 1 つが本家と SHA-256 で一致。Kotlin の部品の署名が JetBrains の「Kotlin Release」の鍵で通った (鍵は keys.openpgp.org から。JetBrains の公式ページで指紋は照らしていない)
  - Android SDK の `sdkmanager` は今は非推奨で、Android CLI を取りに行き、既定で利用状況を送ると表示する。`--no-metrics` で止められる
- 検索結果の要約で見ただけ: Spark・Flink がミラーを使っていた。写しの遅れや URL の変更で壊れた報告 (Travis CI の掲示板)。grpc-java が 2025 年 1 月に例の設定からミラーを外した (理由は不明)。Bitrise が 429 対策に自前のミラーを用意した。改ざんの話は見つからなかった
- 推測: 個人開発者は自分の PC で開発し、部品は PC に残るので、毎回取りに行くのは使い捨ての環境に特有。CI は保存の仕組みで使い回す (このリポジトリの CI も使い回している。ログで確認)
- 判断に使った: D-083

## 2026-11-28

### 入力欄の `:` の候補は、何文字目から出すか
- 入り口: Web 版が #252 (2026-11-28) で入力欄に `#チャンネル`・`:絵文字:` の候補を入れた (アプリにも入れる作業を子セッションに渡した)。
  Web 版は `:` だけで候補を出す (`:([A-Za-z0-9_+-]*)$`)。スマホでは候補が入力欄の上を覆うので、それが当たり前かを疑った
- 確かめたこと: Microsoft Teams の iOS・Android は「`:` の後に 2 文字以上 (例 `:sm`)」で絵文字の候補を出す
  (Microsoft 365 Message Center MC1404321、2026-06-25 公開・10-05 更新。原文で確かめた。2 文字にした理由は書かれていない)
- 確かめていないこと: Discord も 2 文字という話は、別のプロジェクトの Issue の又聞き (検索結果の要約) で、原文は開けていない (lightrun.com の転載は別のページを返した)。
  Slack のヘルプ (https://slack.com/help/articles/202931348) の検索結果の要約には、何文字目からかの記述は無かった
- 推測: `:` だけで出すと、「注意:」のように日本語の直後のコロン (Web 版は CJK の直後を候補の対象にする) で候補が開き、邪魔になりうる

### #149 (実装の後、マージまでに時間がかかる) の材料: PR を作ってからマージまでの時間
- 入り口: 持ち主の Issue #149。振り返りで持ち主と決める話なので、決めるときの材料だけを集めた (直し方は決めていない)
- 確かめたこと (GitHub の PR の作成とマージの時刻。2026-11-15〜11-28 の 30 件):
  - 文書だけの PR: 1〜3 分 (docs-check だけ)
  - リリースの PR (#127・#140・#145・#155・#161): 13〜18 分
  - アプリの変更の PR: 14〜60 分が多い (#132 14 分・#135 16 分・#133 18 分・#138 20 分・#151 20 分・#158 32 分・#144 41 分・#159 50 分・#142 60 分)。
    長いものは #137 (4 時間 25 分) と #131 (10 時間 20 分。測りながら直した)
- 確かめていないこと: 「実装が終わってから PR を作るまで」(子セッションの手元のテスト・主のレビュー) は PR の時刻に出ないので測っていない。
  持ち主の「時間がかかる」が、どの区間 (PR の前・CI・マージの手順・リリース) を指すかは分からない

## 2026-11-29

### 「遅い回線」はどれくらい遅いことを指すか・良いアプリは読み込みの間に何を見せるか (P-2 の残り、D-093)
- 入り口: e2e の遅い回線 (片道 150ms、D-046) は、DevTools の「Slow 4G」(表示上 150ms RTT) 程度でしかない。
  「失敗ではないが長い」読み込みを測るには、もっと悪い回線が要る。どれくらいを「悪い」とするかの当たり前を疑った
- 確かめたこと (原文を開いた。2026-11-29):
  - Chrome DevTools (`front_end/core/sdk/NetworkManager.ts`、devtools-frontend の main): 「3G」(旧名 Slow 3G) は帯域 約 400kbps (`500 * 1000 / 8 * .8`)、
    latency 2000 (表示上の 400ms RTT に補正 5 倍)。「Slow 4G」は 約 1.44Mbps・latency 562.5 (表示上 150ms RTT)。「Fast 4G」は latency 165 (60ms RTT)。
    コメントは「RTT values are multiplied by adjustment factors to make DevTools' emulation more accurate」
  - WebPageTest (`www/settings/connectivity.ini.sample`): 2G は 280/256kbps・RTT 800ms、3GSlow は 400kbps・400ms、3G は 1.6M/768k・300ms
  - Android エミュレータ (developer.android.com の emulator-commandline): `-netdelay` の gsm は 150〜550ms、edge は 80〜400ms。`-netspeed` の edge は 473.6kbps、gprs は 28.8/57.6kbps
  - Telegram Android (DrKLO/Telegram の master、`Components/ChatAvatarContainer.java` の `updateCurrentConnectionState`): チャットの画面では、
    接続の状態が「Waiting for network...」「Connecting...」「Updating...」(strings.xml の `WaitingForNetwork`・`Connecting`・`Updating`) のとき、
    題名の下の副題をその文字に置き換え、つながったら元の副題に戻す。一覧の画面 (`DialogsActivity`) は `setTitleOverlayText` で題名に重ねる (ActionBar.java)。
    つまり「つないでいる」と「つないだ後に最新を取っている (Updating)」を分けて、題名のそばに出す
  - Slack (slack.engineering「Service Workers at Slack」): 起動時は前回保存したものと永続化したストアで先に描き、「If you're online we'll fetch fresh data post-boot」。
    読み込み中の具体的な見せ方 (骨組みの表示など) は、読んだ 2 つの記事には書かれていない
- 確かめていないこと: DevTools の latency が往復かどうか・リクエストごとにどう足すか (読めた範囲には書かれていない)。Lighthouse の数値 (constants.js には無く、読み込み元は読んでいない)。
  Signal の「接続中」の表示 (strings.xml の読めた範囲に無い)。WhatsApp・Discord (Discord のヘルプは 403 で読めなかった)。Meta の 2G Tuesdays の回線の値 (開いていない)
- 判断 (D-093): 極端に遅い回線は、片道 1000ms (往復 2 秒)・帯域 400kbps にした。確かめた中で一番悪い、DevTools の「3G」の latency 2000ms と帯域に合わせた
- アプリとの比べ: アプリには、チャンネルの題名の下に接続の知らせ (D-073) があり、Telegram の置き方に近い。ただし Telegram の「Updating...」に当たる「つながった後に最新を取っている」表示は無い。
  e2e の `slowLoad` の cold_cached (PR #177) で確かめた: 前回の内容が出てから最新が出るまでの約 7 秒、読み込みの表示も帯も出なかった (UI_PRINCIPLES.md 9 章)

### ピン留めは、良いとされるアプリでどこに見えるか (backend #183 をアプリに入れる前に)

入り口: backend にピン留めが入った (`b26578a`)。Web 版にはまだ無く、見せ方の手本が上流に無いので、外を見た。

- Telegram (公式ブログ 2020-10-30、https://telegram.org/blog/pinned-messages-locations-playlists。原文で確かめた): 1 つのチャットに複数ピンできる。
  チャットの上の帯 (top bar) に出て、押すとピンの間を移っていく。全部を別のページで見るボタンもある。
  押したとき会話の中のその位置へ跳ぶか・誰がピンできるか・数の上限は、この記事には書かれていない (未確認)
- Slack (ヘルプ。指定の URL は「チャンネルのタブ」の記事に差し替わっていた。原文で確かめた): ピンしたメッセージはチャンネル・DM の上の「Pins」タブに入る。外すのもそのタブから。
  押したときの動き・上限・誰ができるかは書かれていない (未確認)
- Discord (ヘルプ記事 221421867): 自動の取得は 403 で読めず、ブラウザで開く試みは開発環境の自動の判定で止められた。未確認
- 見立て (確かめていない): 上の 2 つはどちらも「チャンネルの上から一覧に行ける」形。スマホで上の帯を常に出すと読める行が減るので、
  このアプリでは一覧を別に開く形 (題名の近くから) が無難。帯にするかは、ピンが多く使われると分かってから考える

## 2026-12-01

### 検索は、開いたらすぐ打てるか・打つと結果が出るか (探すの手数、D-098)

入り口: 9 章の「探す」が 3 手・4 手で、P-3 (2 手以内) を超えている。当たり前と思っていた「検索は語を入れて検索を押すもの」を疑い、
まずチャットアプリのヘルプ、次に OS の設計の指針を読んだ。

- 確かめたこと (原文を開いた。2026-12-01):
  - Slack (ヘルプ https://slack.com/help/articles/202528808): iOS は「Tap the Search bar at the top of your screen」、Android は「Tap the Search icon at the bottom of your screen」。
    打つ途中で候補の一覧 (suggested results) が出て、iOS は候補か Search を押す、Android は候補を選ぶか Enter で結果の画面へ。
    開いたときにフォーカスがあるかは書かれていない (手順は「Tap the search field and type」)
  - LINE (ヘルプ https://help.line.me/line/smartphone/?contentId=20005810&lang=ja): 「トーク」>画面上部の「検索」をタップ → 入力欄に文字を入力。
    「キーワードを2文字以上入力することでより正確な検索結果を得ることができます」。フォーカス・打つ途中の結果は書かれていない
  - Telegram (公式ブログ 2020-09-30・FAQ): 種類のタブ・日付・送り主で絞れる。開き方・打つ途中の結果は書かれていない
  - Apple HIG (Search fields、https://developer.apple.com/design/human-interface-guidelines/search-fields。ブラウザで描かせて読んだ):
    「If possible, start search immediately when a person types」。専用の場所の検索欄は「consider immediately focusing the field when a person navigates to the area」
    (iPad で仮想キーボードだけのときは、画面を隠さないよう例外)。検索タブのボタン型は「Tapping the search tab brings focus to the search field and displays the keyboard」
  - Material 3 (Search の guidelines、https://m3.material.io/components/search/guidelines。ブラウザで描かせて読んだ): 検索の入り口を選ぶと「focused search」が開く。
    フォーカスした検索は「Show historical suggestions before typing」「Show suggestions or results as someone is typing」「Wait to show suggestions or results until a search is queried」のどれもできる
  - Web 版 (`giracle-frontend-solid` の `5ef9fb5`、`src/routes/search.tsx`): 入力欄の横の検索ボタンを押すと検索する。自動のフォーカス・打つ途中の検索は無い
- 確かめていないこと: Discord のヘルプ (115000468588) は 403 で読めなかった。WhatsApp のヘルプは中身が取れなかった。
  各アプリが実際に開いたときにキーボードを出すか (ヘルプに書かれておらず、実機も無い)
- 判断 (D-098): OS の指針の両方が「開いたらフォーカス」「打つと検索」を勧める・許すので、その形にした。打ちかけの語で走らないよう、手が止まってから・変換中は走らせない


## 2026-12-02

### 待機中の端末に、急ぎ度 (Urgency) の違う Web Push はいつ届くか (#192、S-9、D-102)

入り口: 持ち主の報告 (#192) で、21:29 の通知が 23:15 に届いた。「プッシュはすぐ届くもの」と思っていたが、サーバーは Urgency を指定せずに送っている。
公式の説明では、Web Push の Urgency が Android の優先度にどう写るかが分からない (S-9) ので、説明を探すのをやめて、エミュレータで実際に送って比べた。

- 確かめたこと (CI の `push-urgency.yml`、[実行](https://github.com/1an28/giracle-frontend-kotlin/actions/runs/46694175022)。Android 15 のエミュレータ、配布版、組み込みの FCM 配信):
  - 待機 (deep IDLE) のとき: `Urgency: high` は 3 回とも待機のまま 0.1〜1.6 秒で届いた。`normal` (3 回) とヘッダー無し (2 回) は、120 秒待っても 1 回も届かず、待機を解くと 1 秒以内に届いた
  - 待機でないとき: normal 3.2 秒・high 0.9 秒
  - サーバーが使う web-push は、指定しなければ `Urgency: normal` を付ける (web-push 3.6.7 のソース)。今の送り方は normal にあたる
  - FCM の公式の説明 (「Set the priority of a message」「Android message priority」、2026-12-02 に開いた) は、normal は Doze が明けるまで遅れうる・high は Doze 中でもすぐ届けようとする、と書く。
    Web Push の Urgency との対応は書いていない。新しい `AndroidConfigV2` では、利用者に見える通知 (`RemoteNotification`) は Doze を越えて遅れずに届けるとあるが、
    これは Firebase の送信 API の話で、VAPID の Web Push で送る今の形には当たらない見込み (推測)
- 推測: FCM は Web Push の Urgency を Android の優先度に写している (high だけが待機を越えた)。本番の #192 の遅れは、待機の間 normal が持たれていたことで説明がつく。
  ただし実機の待機は、保守の時間 (maintenance window) で間隔をあけて一時的に明けるので、エミュレータのように「明けるまでずっと」ではない
- 確かめていないこと: 実機・浅い待機 (light idle)・保守の時間での届き方。#192 の遅れの原因が本当にこれか

### 本番の前段は何か (#189 の手がかり)

入り口: #189 (空いた接続が使えなくなっていて、1 往復近く失ってからやり直す) は e2e のローカルのサーバーで見つけた。「本番も同じ作りだろう」と思っていたが、本番の前に何があるかを見ていなかった。
CLAUDE.md には「本番には開発環境からつながらない」とあったが、ネットワークを制限なしにした (D-053) 後は確かめていなかった。

- 確かめたこと (2026-12-02): この開発環境から `https://chat.girak.moe/` と `/api/server/config` に HTTP/2 で届き、200 が返る。応答に `server: cloudflare`・`cf-ray`・`alt-svc: h3` があり、前段は Cloudflare
- backend は `Elysia` の `.listen(3000)` で、`serve` に `idleTimeout` を指定していない (`src/index.ts`)
- 推測: 本番のアプリの接続の相手は Cloudflare (HTTP/2) で、空いた接続を閉じるまでの時間は Cloudflare の値になる。ローカルのサーバー (Bun に直接、HTTP/1.1) で見えた #189 は、本番では同じ形では起きない見込み。
  Bun の `idleTimeout` の既定 (10 秒と記憶しているが、原文を開いていない) と、Cloudflare が空いた HTTP/2 の接続を閉じるまでの時間は確かめていない

### 端末の文字を大きくしている人に、アプリの文字はどう見えるか (#202)

入り口: 「文字の大きさは設定でいくらでも合わせられる」と思っていたが、アクセシビリティ (TalkBack・大きい文字) は RESEARCH.md にも DECISIONS.md にも一度も出てこない。
使う人の側の設定 (端末の文字の大きさ) が、アプリの中でどう効いているかを見ていなかった。

- 最初の見立て (誤りだった): `GiracleTheme` は `LocalDensity` を `Density(Float, Float)` (線形の `DensityImpl`) で置き換えているので、端末の非線形の拡大 (`Density(context)` の `DensityWithConverter`) を外している、と考えて #202 にした。
  端末 2.0 で 22sp が 44dp (本来 35dp) になると書いたが、これは線形と仮定して計算した値だった
- 確かめたこと (子セッションが Robolectric sdk 35 で、主セッションが `javap` で): `DensityImpl` でも、`Density` の既定の `toDp(TextUnit)` (`FontScaling`) が `isNonLinearFontScalingActive` を通って換算表を引くので、
  非線形の拡大は保たれている (端末 2.0 で 22sp = 35.0dp)。アプリのコードは変えず、保たれることをテストで固定した (D-104)。
  学んだこと: クラスの名前 (`DensityImpl` = 線形) から振る舞いを決めつけず、実際の値を出して確かめてから Issue にする
- 端末 2.0 で画面を描くと、システムメッセージの名前と本文が重なって読めなかった (#205)
- アクセシビリティの自動の確かめ: Compose 1.8 から `enableAccessibilityChecks()` (ラベルの欠け・色の対比・押せる範囲の小ささ・読み上げの順) がある。
  公式の説明 (`ui-test-junit4-accessibility` の package-summary、2026-12-02 に開いた) に「This requires API 34+ (Android U), and currently does not work on Robolectric.」とある。
  このアプリの画面のテスト (`UiScreenshotTest`) は Robolectric なので入れられない。使うなら CI のエミュレータで動く計測器のテスト (androidTest) を新しく作ることになる。押せる範囲は既に `TouchTargetCheckTest` で見ている
- コードで見たこと: アイコンボタンの多くにはラベルがある。メッセージの行は `combinedClickable(onClick = {}, onLongClick = …)` で、押しても何もしない「押す」が付き、長押しで何が起きるかの説明 (`onLongClickLabel`) が無い
- 確かめていないこと: TalkBack で、メッセージの行・リアクション・すべらせて返す動きが読み上げ・操作できるか
- 続き (2026-12-18、子セッション、D-143): 入り口は「`enableAccessibilityChecks` を当てるには androidTest が要る」という前の見立てを疑ったこと。
  Compose・Espresso の検査はテストと同じプロセスの画面にしか当たらず、配布版を外から操作する e2e には当てられない。その下の ATF (4.1.1) は
  `AccessibilityHierarchyAndroid.newBuilder(AccessibilityNodeInfo, Context)` で、UiAutomation が取った別のアプリの要素の木を受け付ける (jar を `javap` で見た。
  Accessibility Scanner と同じ使い方とみられるが、Scanner の作りは読んでいない)。e2e で 20 画面に当て、スイッチの名前が読まれない問題などを見つけた (数と一覧は D-143)
- 続き (2026-12-21、子セッション、D-149): 入り口は「ATF を大きい文字で回せば、切れ・重なりも見つかる」と思っていたこと。端末の文字 2.0 で回しても、
  チップが 1 文字ずつ縦に潰れた画面 (UiScreenshotTest で見つけた) を ATF は 1 件も出さなかった。ATF の確認は読み上げ・押せる範囲・色の比で、配置の崩れは見ない。
  そこで要素の木の大きさから押し縮め・重なりを数える確認を e2e に足した。崩れていたのは、どれも横に並べた `Row` の中のチップ・ボタンで、文字の長い日本語の部品を横に並べると起きやすい (見立て)

### ミュートしたチャンネルでも、自分宛ての数は出すか・未読の印と並べるか (#212、D-107)

入り口: 「自分宛ての数のバッジは、ミュートしたら当然消える」と思っていた。Issue には「良いとされるアプリの多くはミュートでもメンションは数える」とあったが、確かめていなかった。

- 確かめたこと (2026-12-02、公式の説明を自分で開いた): Slack は、ミュートした会話でも、メンション・DM があれば数のバッジが出る (「Mute channels and direct messages」)。
  未読は名前を太字にし、メンションは数のバッジ (「Guide to Slack notifications」)。つまり太字とバッジが並ぶ。
  Element は逆で、部屋のミュートはメンションも通知しない (「Mute: You won't be notified, even if your name or a keyword is mentioned.」。docs.element.io の Notification Settings)。
  「多くのアプリがミュートでもメンションを数える」は 2 つのうち 1 つにしか当たらない。
- 確かめられなかったこと: Discord の公式の説明は、ブラウザ (Playwright の Chromium) でも Cloudflare に止められて読めなかった (3 本とも本文 267 文字)。検索の要約はあるが根拠にしない。
- 決めたこと: D-107 (Slack に寄せる。このアプリでは、ミュート中の自分宛ても受信箱に入り (手元のサーバーで確かめた)、「通知」の行の合計に入るため、行も合わせる)。

### 起動時の読み込みが回線の失敗で止まったとき、良いとされるアプリはどうやり直すか (#218、D-110)

入り口: 「読み込みが失敗しても、回線の知らせか WebSocket の再接続がやり直してくれる」(D-057) と思っていた。#218 の e2e の記録で、ログインの直後は WebSocket がまだ動いておらず、
きっかけが 1 つも来ないことが分かった。「利用者の操作か回線の変化を待つ」のが普通なのかを疑い、ほかのアプリの作りを原文で見た。

- 確かめたこと (2026-12-02、ソースを取得して読んだ):
  - Element X Android `appnav/.../SyncOrchestrator.kt` (develop `b3f6920`): 同期が `Error` になったら、前面で回線があるときだけ、1・2・4・8・16・32 秒と延ばしてやり直し、以後 32 秒ごと (回数の上限なし)。
    30 秒続けて動いたら数を戻す。コメントに「Nothing else will ever restart it, so do it from here, else the application is stuck」とあり、#218 と同じ穴を塞いだもの
  - Element Web (matrix-js-sdk `src/sync.ts`、develop `389395b`): 起動の手順 (プッシュルール・フィルタ) が失敗したら `recoverFromSyncStartupError` で、2〜7 秒後から 5〜10 秒ごとに `/versions` を問い合わせ、
    届いたら失敗した手順をやり直す。やめるのはトークンが無効なとき (`M_UNKNOWN_TOKEN`) だけ。400・404 は「届いた」と見なす
  - Signal Android `jobmanager/impl/BackoffUtil.java` (main `2dd5703`): 2 の累乗の秒に上限を付け、0.75〜1.25 倍にずらす
- 見立て: Signal は内容を端末に持ち、起動時にサーバーから読み込むものが無いので、この点の比べる相手には向かない
- 決めたこと: D-110 (回線の失敗と 5xx は、上限のある間隔で黙ってやり直す。Element のような回数の無制限はやめ、上限の後はきっかけを待つ)
- 確かめていないこと: Slack・Discord・Telegram の同じ場面の動き (公式の説明に書かれている場所を探していない)

## 2026-12-06

### `:code:` と打った絵文字は、いつ・どこで絵文字になるのが普通か (#231、D-118)

入り口: 「絵文字は候補から選ぶもの」と思っていた。持ち主は候補を選ばずに `:hogehoge:` と打ち、Web 版では絵文字になったと書いた (#231)。
ほかのアプリで `:code:` を打ったときにどこで変わるのか、IME の変換中をどう扱うのかを見た。

- 確かめたこと (2026-12-06、子セッションが原文を読ませた。web-fetch のエージェントが引用で返したもの):
  - Zulip (「Emoji and emoticons」のヘルプ): 「Type the full emoji name followed by `:`, or select an emoji from the list of suggestions.」。閉じの `:` で入れる使い方が、候補を選ぶのと並べて書かれている
  - Slack (「Use emoji and reactions」のヘルプ): 「type a standard emoji code in the message field, using a : colon followed by the code or emoji alias.」。閉じの `:` を打ったときに何が起きるかは書かれていない
  - Element Web (`apps/web/src/components/views/rooms/BasicMessageComposer.tsx`、develop): 打っている間に自動で変えるのは `:)` のような顔文字だけ (`REGEX_EMOTICON_WHITESPACE`、後ろに空白を打ったとき)。`:code:` は変えない。
    IME の変換中 (`compositionstart`〜`compositionend`) は入力の処理を飛ばし、変換が終わってから変える
- 確かめられなかったこと: Discord の公式の説明・コミュニティの投稿は 403 で読めなかった。検索結果の題名に「emoji codes convert to emojis when inside code tags」(コードの中でも変わってしまう、という不具合の報告) があるが、本文を読んでいないので根拠にしない。
  Mattermost の説明のページは本文が空で読めなかった
- 見立て: Slack・Zulip・Mattermost などは本文に `:code:` を文字のまま持ち、描くときに絵文字にする作りとみられる (Zulip の例の書き方から。確かめていない)。
  Giracle では受け取る側 (Web 版・アプリ) が `:<code>` しか絵文字として描かないので、描く側ではなく送る側で変える必要がある
- 確かめたこと (子セッションが JVM のテストで): 入力欄の InputTransformation の中で `:code:` を変えると、IME が `:` を変換中の文字に含めていたとき (`setComposingText(":smile:")` の後に続けて打つ)、
  変換中の文字が確定して IME の続きの編集と食い違い、本文が `:<smile>:<smile>x:smile:x` のように二重になった。Element と同じく、変換中の文字が無いときだけ変えることにした
- 決めたこと: D-118

### 返信を選んだら、世界的に良いとされるチャットアプリは入力欄にフォーカスを移してキーボードを出すか (D-119)

入り口: 「返信を選んだら、入力欄を押さなくても打ち始められるのが普通」と思っていた (ROADMAP の「返すの手数 3 → 2」の前提)。普通かどうかを確かめていなかった。

- 確かめたこと (2026-12-06、子セッションがソースを取得して grep した。行番号はその時点の `main` / `master` のもの):
  - **Signal Android** (`conversation/v2/ConversationFragment.kt`): 長押しのメニューの返信 (3250 行付近) も、すべらせる返信 (`ConversationItemSwipeCallback(…, this::handleReplyToMessage)`、1909 行付近) も
    `handleReplyToMessage` に入り、引用を入力欄に付けた後 `inputPanel.clickOnComposeInput()` を呼ぶ (3567〜3590 行)。
    `InputPanel.java` の `clickOnComposeInput()` は `composeText.performClick()` (440 行)。**返信の後に入力欄を押した扱いにする作り**。
    `performClick()` がキーボードまで出すかは読んでいない (EditText の挙動からの推測)
  - **Telegram Android** (`ChatActivity.java`): 返信は長押しの選択肢 (35284 行) もすべらせる返信 (5245 行) も `showFieldPanelForReply` → `showFieldPanel` (15587〜16431 行)。
    その中の `chatActivityEnterView.showTopView(true, openKeyboard)` (16352 行) に渡す `openKeyboard` は `false` (15615 行。`true` にする行は 15620 行でコメントアウトされている)。
    `openKeyboard()` を呼ぶのは検索欄を閉じたとき (15611 行) だけ。**この関数からは、返信でキーボードを出す作りは見つからなかった**。
    一方、文字を選んで「引用」したとき (`onQuoteClick`) は `openKeyboard()` を呼ぶ。`showTopView` の中身は読んでいないので、返信でフォーカスが移らないとまでは言えない
- 確かめられなかったこと (公式の説明を探したが、記述が見つからない・開けなかった):
  - Slack: ヘルプ「Use threads to manage conversations」を開いたが、キーボードの記述は無い (手順は「Tap Reply in Thread, or tap the Add a reply field」)。
    これは「出ない」の根拠にはならない (書いていないだけ)
  - Discord (support.discord.com は 403)・WhatsApp (faq.whatsapp.com は記事に届かず)・LINE (ヘルプの 3 ページに返信の記事が見つからず): 原文を読めていない。検索の要約は根拠にしない
  - Element Android・Mattermost mobile: ソースの深いファイルを開けず、読めていない
- 見立て: 読めた 2 つが割れている (Signal は返信で入力欄を押した扱い、Telegram は返信の関数ではキーボードを出さない作り)。「良いとされるアプリはどれも出す」とは言えない。
  それでも、返信は打つために選ぶ操作で、出さなければ入力欄を押す 1 手が増える (UI_PRINCIPLES 9 章の手数) ので、このアプリは Signal 側に倣う (D-119)

### 絵文字の候補に出す名前は、打った文字に合うものか・先頭一致は前に出すか (#234、D-121)

入り口: Web 版と同じ「最初のショートコード」を出すのが当たり前だと思っていた。`:smil` と打って `grinning_face_with_closed_eyes` が出たのを見て、
Web 版に合わせること自体を疑い、まず「受け取る側が 2 番目以降のコードも描くか」を確かめ、次にほかのチャットアプリの作りを読んだ。

- 確かめたこと (2026-12-06、子セッションが原文を取得して読んだ):
  - Web 版 (giracle-frontend-solid `a873d77`) の受け取り側は `emojiDB.getEmojiByShortcode(code)` (`RenderEmoji.tsx`・`pmEmojiNodeView.ts`・`CustomEmoji.store.ts`)。
    emoji-picker-element 1.30.x の `database.js` の `getEmojiByShortcode` は、`getEmojiBySearchQuery` の結果から **`shortcodes` のどれかが一致する**ものを返す (最初のコードだけではない)。
    → Web 版は `:smile` も `:grinning_face_with_closed_eyes` も同じ 😄 に描く。アプリも `Emojis.install` が全ショートコードを `byCode` に入れる (`EmojisTest` の `resolve("smile")` = 😄 で確かめた)
  - Mattermost (`emoticon_provider.tsx`・`emoji_utils.tsx`、`5ce5eb3`): 標準絵文字の `short_names` を順に見て、**打った文字を含む最初の名前**を候補の名前にする (`matchedArray.push({name: alias, emoji})`)。
    並べ替え (`compareEmojis`) は、名前が打った文字で**始まるものを先に**。残りは自前の規則
  - Slack・Discord: 公式のヘルプ・フィードバックの検索 (2026-12-06) では、候補が別名のどれを出すかの記述は見つからなかった。Discord の利用者の要望には「先頭一致を先に」「別名で探したい」があるが、今の動作の説明ではない。**確かめていない**
- 決めたこと: D-121 (候補の名前と入れるコードは、打った文字で始まるショートコード → 含むもの → 最初のもの。コードが打った文字で始まる候補を前に、残りは emojibase の順)
- 確かめていないこと: Slack・Discord の実際の動き (製品を動かして見ていない)

### 空いた接続は、誰が何秒で閉じるか (#189)
- 入口: #189 は「使い回した接続が使えなくなっていた」。当たり前に思っていた「サーバーは空いた接続をしばらく保つ」を疑い、経路の途中のそれぞれが何秒で閉じるかを、文書と実測で確かめた
- 測った値 (主セッションが、この開発環境で `devtools/start-local-stack.sh` を立て、生のソケットで 1 回問い合わせて待った): e2e が使う `localhost:3333` (vite = Node が転送) は 6.0 秒、backend の `localhost:3000` (Bun + Elysia) は 32.0 秒で閉じられた
- 公式の文書 (別のエージェントが原文を読み、該当の文を引用した): Bun.serve は既定 10 秒 (bun.sh/docs/api/http)。Elysia は `serve.idleTimeout` の既定を 30 秒にする (elysiajs.com/patterns/configuration。測った 32 秒と合う)。
  Cloudflare は利用者との間の HTTP/1.1 の keep-alive・HTTP/2 の idle とも 400 秒で、変えられない (developers.cloudflare.com/fundamentals/reference/connection-limits/)
- アプリの OkHttp 5.5.1 は `ConnectionPool` を設定しておらず、既定は 5 分 (主が javap で `ConnectionPool()` を読んだ)
- e2e の slowLoad (#189 が起きた回) の経路は、端末 → adb reverse → `latency-proxy.py` (3336、片道 1000ms) → vite (3333) → backend (3000)。
  中継は空いた接続を自分では閉じず、上流が閉じた知らせを片道ぶん遅らせて端末へ伝えるだけ (レビュー役が `.github/scripts/latency-proxy.py` を読んで確かめた。主は読んでいない)。
  遅れて届く間に送った問い合わせが失われる、という #189 の見立ての仕組みは、この中継が作っている
- 見立て (確かめていない。#189 の記録の時刻と vite が閉じた時刻は突き合わせていない): #189 は e2e の経路 (vite が約 6 秒で閉じる) によるもので、本番 (Cloudflare が 400 秒保つ。OkHttp は 300 秒で捨てる) では起きにくい。携帯の回線の途中が先に切る場合は別

### 最初につながる前に取った内容と、受信が始まった後をどうつなぐか (#242、D-124)

入り口: 「取り直しはつなぎ直しのときだけでよい (最初の接続の前に取ったものは最新)」を当たり前と思っていた。#242 の CI の記録で 10 秒の間が開いた回を見て、
最初の接続の前後でも抜けが出ること自体を疑い、Web 版と、受信の始まりと初めの取得の順を決まりとして書いている Zulip を読んだ。

- 確かめたこと (2026-12-06):
  - Web 版 (giracle-frontend-solid `a873d77`。子セッションが clone して `src/WS/WScontroller.ts`・`src/utils/InitLoad.ts` を読んだ):
    `InitLoad` は問い合わせを待たずに投げ、そのまま `initWS()` を呼ぶ (読み込みと接続が並ぶ)。`onopen` は `//初回接続時は再同期不要` で、最初の接続では取り直さない。
    つなぐ試みが閉じると `scheduleReconnect` が `FLAGwsReconnect = true` にし、次の `onopen` で `resyncAfterReconnect` (読み込みのやり直し・全チャンネルの履歴を空に・開いているチャンネルを 20 件取り直す)。
    → 最初の試みが一度でも失敗すれば取り直すが、最初の試みがつながるまでの間に取った履歴の抜けは扱っていない
  - Zulip (別のエージェントが https://zulip.readthedocs.io/en/latest/subsystems/events-system.html の「The initial data fetch」を読み、原文を引用した):
    先に受信の列 (event queue) を作り、その後で状態を (原子的でなく) 取り、取っている間に列に溜まった知らせを取った状態に当てる
    ("we use a more complicated algorithm that can produce the atomic result from non-atomic subroutines.")。
    つまり「受信を先に始め、その後に取る。間に届いたものは後から当てる」の順で、抜けが出ない作り
- 見立て: Giracle のサーバーには列の番号 (`last_event_id` のようなもの) が無いので、Zulip の作りはそのまま使えない。
  このアプリは「受信が効き始めた後に取ったもの・取っている最中のもの (間に届いたものは控えに入る) は抜けない」の形に寄せ、
  効き始めより前に取り終えていたものだけを取り直す (D-124)。受信の購読を読み込みより先に始めれば Zulip の順にもっと近づくが、範囲が広いので別の作業にする
- 確かめていないこと: Slack・Discord・Matrix のクライアントが最初の接続の前後をどうつないでいるか (読んでいない)
### 送る前に本文の前後の空白を削るか (#139)
- 入口: 「チャットアプリは送る前に本文を trim する」という思い込みを疑い、各アプリが本当に削っているかをソースで確かめた
- 確かめたこと (子セッションが原文を読んだ。2026-12-06):
  - Signal Android: `conversation/v2/ConversationFragment.kt` の `sendMessage(body: String = composeText.editableText.toString().trim(), …)`。前後の空白・改行をすべて削って送る
  - Element Web: `apps/web/src/components/views/rooms/SendMessageComposer.tsx` は `if (!content.body.trim()) return;` で空の判定にだけ使い、本文 (`textSerialize`) は削らない
  - Giracle Web 版: 空の判定にだけ `trim()` を使い、本文は削らない (主セッションが読んだ)
  - Mattermost webapp: 読めた範囲 (`advanced_text_editor.tsx` の要約と `use_submit.tsx`) では、空の判定以外に削る処理は見つからなかった。送る経路の全部は読んでいないので**確かめていない**
- 確かめていないこと: Discord・Telegram は公式の文書に記述が見つからず、利用者の報告 (Discord のフィードバック「Keep Line Breaks At The Beginning Or End Of Messages」など) と Stack Overflow の回答で「前後を削る」とあるだけ。Slack・LINE は調べていない
- 決めたこと: D-125 (前後の空行と末尾の空白を削り、最初の行の字下げは残す)

### 続けて送られた短い行を、良いとされるチャットアプリはどう押させているか (#75、D-131)

入り口: 「押せる範囲は 48dp」を当たり前として、続けて送った 1 行のメッセージ (24dp) を足りないものと数えていた (D-055)。
48dp にすると読める量が半分になる (D-131 で測った) ので、密に並べるアプリが、押し間違いをどう扱っているかを見た。

- 確かめたこと (2026-12-06、子セッションがソースを取得して読んだ):
  - **Element X Android** (`develop`、raw.githubusercontent.com から 2026-12-06 に取得): `TimelineItemEventRow.kt` は、続く出来事 (`groupPosition` が新しくない) の上に `Spacer(2.dp)`、
    新しい組の始まりに `Spacer(16.dp)` を置く。長押しは吹き出し (`MessageEventBubble.kt` の `combinedClickable`) が受ける。
    長押しで出るシート (`ActionListView.kt`) の先頭に `MessageSummary` (送った人のアバター・本文 1 行 (`maxLines = 1`)・送った時刻) を出し、その下にリアクションと操作を並べる
  - **Signal Android** (`main` の `a9e65a5`、2026-12-03): 長押しの重ね (`conversation/v2/ChatReactionOverlay.kt`) は、画面全体に暗い幕
    (`reactions_screen_light_shade_color` / `dark_shade_color`) を引き、押した行の写し (`snapshot`、コメントは「A picture of the row that was pressed, standing in for the real one」) を幕の上に出す。
    写しの置き場所は `ReactionOverlayPlacement.kt` が決め、入りきらなければ縮める (`snapshotScale`)。吹き出しの上下の余白は 7dp (`message_bubble_top_padding` / `message_bubble_bottom_padding`)
  - **Telegram Android** (`master` の `7606ec2`、2026-12-04): `ChatActivity.java` の `createMenu` は、メニューを出すときに一覧のスクロールを止め (`chatLayoutManager.setCanScrollVertically(false)`)、
    `dimBehindView(v, true)` で押した行 (`v`) 以外を暗くする (幕の濃さ 0.2)
- 確かめたこと (2026-12-06、web-fetch のエージェントが公式ページを読み、引用で返した):
  - Slack (「Edit or delete messages」「Use emoji reactions」のヘルプ): Android では「Tap and hold the message」の後にメニューから選ぶ、とだけ書かれている。
    メニューに押したメッセージを出すか・色を変えるかの記述は無い。スマホでの密な表示の記述も無い
  - Discord: ヘルプ (support.discord.com) は 2 ページとも 403 で読めなかった。公式ブログの一覧に長押しのメニュー・メッセージの密さの記事は無く、
    「Squircles, Styles, and Spacing」(2026-08-04) は入力欄と形の話で、メッセージの間隔には触れていない
- 見立て: 読めた 3 つ (Element X・Signal・Telegram) は、どれも続けて送った短い吹き出しを 48dp まで高くしていない (Element X は間を 2dp、Signal は吹き出しの余白 7dp。1 行の吹き出しの高さそのものは測っていない)。
  代わりに、長押しの後に **押したものを見せる** (要約を出す・押した行だけを幕の上に出す) 作りが揃っている。押し間違いを減らすのではなく、操作の前に気づかせる方を選んでいる
- 決めたこと: D-131 (高さを変えず、メニューに本文を出し、選んだ行の色を変える)
- 確かめていないこと: Slack・Discord の実際の動き (製品を動かして見ていない)。3 つのアプリの 1 行の吹き出しの高さ (dp)

## 2026-12-18

### 「ブラウザ以外のアプリがあればそのアプリで開く」は、`REQUIRE_NON_BROWSER` で足りるか (#258)

入り口: 主セッションは「`FLAG_ACTIVITY_REQUIRE_NON_BROWSER` で試し、`ActivityNotFoundException` なら今の開き方」を定石とみていた。
定石と呼ばれる理由 (何のための仕組みか) を原文で確かめずに作ると、効かないものを入れるおそれがあるので、先に仕組みを読んだ。

- 確かめたこと (2026-12-18、子セッションが developer.android.com の原文を取得して読んだ):
  - `Intent` のリファレンス: 「`FLAG_ACTIVITY_REQUIRE_NON_BROWSER` (API 30 で追加)。`startActivity()` に渡す Intent にこの旗があると、**ブラウザではない結果に解決されるときだけ**起動する。
    無ければ `ActivityNotFoundException`」
  - 「Package visibility: use cases」(training/package-visibility/use-cases): 旗があると、(1) ブラウザを直接起動するはずだったとき、(2) 選択ダイアログの選択肢がブラウザだけのとき、に例外になる。
    例外のあとは Custom Tabs で開く例が載っている (旗の目的は「ブラウザ以外が受け持つなら任せ、ブラウザだけなら Custom Tabs で自前に開く」)。
    `FLAG_ACTIVITY_REQUIRE_DEFAULT` (API 30) を足すと、選択ダイアログが出るはずのときも例外にできる
  - 同じ頁: URL を開く `startActivity()` は**パッケージの可視性を要らない**ので、`<queries>` は足さなくてよい (暗黙・明示のどちらの Intent も)。
    `<queries>` が要るのは `queryIntentActivities()` などで事前に調べるとき
  - 「Behavior changes: all apps」(Android 12): 「Android 12 以降、一般的な web Intent は、**そのドメインについてアプリが承認されているときだけ**そのアプリの Activity に解決される。
    承認されていなければ、ユーザーの既定のブラウザに解決される」。承認は App Links の検証、またはユーザーが設定でドメインを結び付けること
  - Compose の `AndroidUriHandler.openUri` (androidx-main のソース): `Intent(ACTION_VIEW, uri)` を作って `startActivity` するだけ (Activity の外なら `FLAG_ACTIVITY_NEW_TASK` を足す)。旗は付けていない
- 確かめたこと (Firefox for Android の `AppLinksUseCases.kt`、main を読んだ): リンクを外のアプリへ渡すかどうかは、`queryIntentActivities` と `resolveActivity(MATCH_DEFAULT_ONLY)` の結果から、
  既定の受け持ちがブラウザかどうかを見て決めている。システムの「既定」を尊重する作り
- 見立て (原文からの推論。実機では確かめていない):
  - **今のアプリは、システムが「アプリが受け持つ」と解決したリンクを、すでにそのアプリで開いている** (Compose が旗なしで `ACTION_VIEW` を投げるため)。
    `REQUIRE_NON_BROWSER` を付けて、例外のときに今と同じ `ACTION_VIEW` へ戻すだけでは、**結果は今と変わらない** (旗が例外にするのは、今の開き方でもブラウザが開く場面だけで、その後の動きが同じなので)。
    旗が効くのは、例外のときに Custom Tabs など別の開き方へ変える場合だけ
  - したがって、X のリンクがブラウザで開く原因は、Android 12 以降なら「X がそのドメイン (twitter.com / x.com / t.co) について承認されていない」(App Links の検証が通っていない、
    または設定「既定で開く」でリンクを追加していない) 見込みが高い。Android 11 以下なら、既定がブラウザに決まっている見込み。どちらも、アプリ側の旗では変わらない
  - アプリ側で変えるなら、システムの解決を飛ばして、パッケージを指定して明示的に投げる (`setPackage`) しかない。ただし (a) どのアプリが受け持つかを、承認されていないアプリも含めて調べる方法が要る (下の AOSP の確かめで、見つかった)、
    (b) 調べて見つけても、ユーザーが設定で選んだ既定 (ブラウザ) を上書きすることになる
- 確かめたこと (2026-12-18、子セッションが AOSP の `android16-release` のソースを取得して読んだ。`CrossProfileIntentResolverEngine.java` の `filterCandidatesWithDomainPreferredActivitiesLPrBody` と
  `DomainVerificationUtils.java` の `isDomainVerificationIntent`):
  - 受け持つアプリの絞り込みは、`isDomainVerificationIntent(intent, flags)` が true のときだけ行う。true になるのは、web Intent (ホスト付き) で、
    カテゴリが無い・BROWSABLE だけのときは `MATCH_DEFAULT_ONLY` を付けて問い合わせたとき、カテゴリが DEFAULT + BROWSABLE のとき、など
  - true のとき、承認されたアプリが無ければ**ブラウザだけ**を返す (`filterToApprovedApp` の結果が空なら `includeBrowser`)。これが暗黙の `startActivity` の解決
  - false のとき (カテゴリ BROWSABLE だけ + `MATCH_DEFAULT_ONLY` を付けない、など) は、特定のドメインを受け持つアプリ (`undefinedList`) を承認に関わらず全部返し、ブラウザも足す
    (`MATCH_ALL` ならブラウザは全部)。つまり、**`queryIntentActivities` に `MATCH_DEFAULT_ONLY` を付けなければ、承認されていないアプリも返る** (ソースからの読み取り。Android 16 のもの。実機では動かしていない)
  - ブラウザの見分け方: ソース内部では、どのホストでも受け持つフィルター (`handleAllWebDataURI`) のアプリを「ブラウザ」としている。`ResolveInfo.handleAllWebDataURI` は公開 API にあるか確かめていないので、
    アプリ側では「ホストが無関係な URL (`https://app-links.invalid/`) の問い合わせに出るアプリ」を、ブラウザの集まりとみなす
- 確かめたこと (「Declare package visibility needs」の原文): `<queries>` の `<intent>` には `<data android:scheme android:host>` を書け、`scheme` と `host` には `*` が使える (path・port は書けず、`*` 扱い)
- 確かめていないこと: 持ち主の端末の Android の版・X の版・設定の状態。実機で X のリンクがなぜブラウザになるか。
  Android 11 以下の `queryIntentActivities` の挙動 (ソースを読んでいない。承認の絞り込みはそもそも Android 12 から)。
  `<queries>` の `host="*"` が、ホストを特定したフィルター (twitter.com) のアプリを実際に見えるようにするか (原文は `host` に `*` を使えると書くだけで、この組み合わせの例は読んでいない)
- 決めたこと: D-134 (問い合わせでブラウザ以外の受け持つアプリがちょうど 1 つなら、そのパッケージを指定して開く)

### 添付の `Cache-Control` が `private` になっても、アプリの手元のキャッシュは効くか

入り口: ROADMAP に「backend で添付ファイルの `Cache-Control` が `public` から `private` に変わった。アプリの OkHttp の手元のキャッシュは効くままの見込みで、確かめていない」が残っていた。
「`private` は手元に置かない」と思い込みやすいので、アプリの画像が実際にどこに置かれるかから確かめた。

- 確かめたこと (2026-12-18、主セッションが原文を読んだ):
  - backend `b2f70b2` の `src/components/Message/message.module.ts`: 添付 (`GET /message/file/:fileId`) は `private, max-age=604800`、URL のプレビューの画像 (`/message/url-thumbnail`) は `public, max-age=604800` (どちらも 1 週間)。`server.module.ts` の画像は `public, max-age=259200`
  - アプリの画像は Coil 3.6.3 の disk cache (`GiracleApp.kt`、`cacheDir/img`、256MB) に置く。`cacheStrategy` は設定していない (`grep` で確かめた)
  - Coil 3.6.3 (タグ `3.6.3`) の `DefaultCacheStrategy`: 読むときは「いつも disk cache の応答を返す」、書くときは 2xx (と 300・301・404 など) をすべて書く。`Cache-Control` を見ない
  - OkHttp 5.5.1 (タグ `parent-5.5.1`) の `CacheStrategy.isCacheable`: 200 などは `no-store` が無ければ置ける。302・307 は `Expires`・`max-age`・`public`・`private` のどれかがあれば置ける (`private` も置ける側)。OkHttp は自分を private cache として扱う (コメント)
  - Coil は画像の取得にアプリの OkHttp を使い (`GiracleApp.kt` の `OkHttpNetworkFetcherFactory(callFactory = { graph.http })`)、その OkHttp には 64MB の cache が付いている (`AppGraph.kt` の `buildOkHttp(prefs, File(cacheDir, "http"))`、`Http.kt` の `okhttp3.Cache`)
- 分かったこと: `private` に変わっても、Coil の disk cache にも OkHttp の cache にも置かれる。アプリの側で直すことは無い
- 確かめていないこと: 実機で 2 回目の表示が通信なしで出るか (動かしていない)

## 2026-12-21

### Android 18 の動作変更は、このアプリのどこに当たるか

入り口: ROADMAP の「Android の新しい版の動作変更」は Android 17 (2026-11-13) で止まっていた。「次の版はまだ先」と思い込んでいたが、
確かめると Android 18 の Beta 1 (2026-12-03)・Beta 2 (2026-12-17) が出ていた。

- 読んだこと (2026-12-21、主セッションが web-fetch の補助のエージェントに developer.android.com の behavior-changes-all・behavior-changes-18・release-notes・get を取らせ、その抜粋と要約を読んだ。
  主は原文を直接は見ていない。前の 2 つは同じ文書が返り、前半およそ 4 万字だけが原文の抜粋で、後半はエージェントの要約。release-notes は全文が取れた、とエージェントは報告した):
  - すべてのアプリ (targetSdk に関わらず): 「Elevated process memory limits」。見える画面が無いプロセスで、foreground service の型 `specialUse`・`dataSync` などが対象
    (見える Activity・分割画面・PiP・開いた Bubble があるプロセスは外れる。通知が数えられるかは書かれていない)。
    超えてもすぐには終わらず、猶予の後にページの回収と zRAM への追い出しをされる。`ApplicationExitInfo.REASON_MEMORY_LIMITER` で終わることもある。
    値は端末の RAM で決まり、ページに数値は無い。`adb shell am memory-limiter status`・`dumpsys meminfo` の Limit の行で見る。ベータの間に段階を追って効く
  - targetSdk 38 から: `ACTION_SEND`・`ACTION_SEND_MULTIPLE` の `EXTRA_STREAM` に、URI の読む許可が自動で付かなくなる (`FLAG_GRANT_READ_URI_PERMISSION` を自分で付ける)。
    値ベースのクラス (`Integer` など) での `synchronized` が許されなくなる。WebView の `getAllowContentAccess()` の既定が false になる。Camera1 の `open()` が失敗する。
    写真の選択で位置の情報が既定で消される。このうち URI の許可は、behavior-changes のページでは要約の部分にあり、release-notes ではエージェントが原文として引用した
  - Beta 1 の既知の不具合に、通知の欄での返信 (メディアの通知が出ているとき、送った文が切れる) があり、Beta 2 で直ったとある
  - エミュレータの画像: Google の sys-img の一覧 (`sys-img2-3.xml`) に `system-images;android-38.0-beta2;google_apis_ps16k;x86_64` がある (一覧を読んだ。動かしてはいない)
- 確かめたこと (主セッションがコードを grep した): 常時接続モードの service は `specialUse` (AndroidManifest.xml)。添付の共有の送り出し (`ShareFiles.kt`) は
  `FLAG_GRANT_READ_URI_PERMISSION` を付けている。`synchronized` は Map・LruCache などに対してで、値ベースのクラスではない。WebView・Camera1 は使っていない。
  写真の選択 (`PickVisualMedia`) で `setRequireOriginal` は使っていない
- 見立て: targetSdk 38 で当たる変更は、今のコードでは直すところが見当たらない。気をつけるのは、すべてのアプリに当たるメモリの制限で、常時接続モードで画面を閉じているときに当たりうる
  (このアプリのそのときのメモリの量はまだ測っていない)
- 次: 子セッションが Android 18 Beta 2 のエミュレータで e2e を回し、常時接続モードのメモリを測る (2026-12-21 に依頼)
- 結果 (2026-12-21、子セッション): Android 18 Beta 2 のエミュレータで e2e が通った。常時接続で画面を閉じたときの RSS は約 221MB で、
  エミュレータ (RAM 4GB) の `am memory-limiter status` が示す見える画面の無いプロセスの `memHigh` 922MB に遠い。値と logcat の比べは D-148
- 読んだこと (2026-12-21、子セッションが web-fetch の補助のエージェントに behavior-changes-all と topic/performance/memory/app-memory-budgets を取らせ、原文の抜粋を読んだ。
  どちらも前半およそ 4 万字が原文で、後半は要約):
  - 対象の前面サービスの型は `connectedDevice`・`dataSync`・`health`・`location`・`mediaPlayback`・`mediaProjection`・`remoteMessaging`・`specialUse`・`systemExempted`。
    `camera`・`microphone`・`phoneCall`・`shortService` などは初めのベータでは限度なし
  - 「Active instrumentation tests are exempt from role limits.」。この e2e の確認用 APK は自分のパッケージを計測し (`targetPackage` の指定なし)、アプリは別のプロセスなので、アプリは外れない見込み (見立て)
  - `dumpsys meminfo` の `Limit` の行 (`Limit Source` が `Process role`) を見る。`Limit: none` なら、その版では役割の限度が効いていない。Beta 2 のエミュレータでは行そのものが無かった (D-148)
  - 限度を試す: `am memory-limiter manual <pid> <size>MB` (`MB` を付けないと 20 以上はバイトと読まれる)、`am memory-limiter ignore <uid>`。`android:largeHeap` では上がらない
  - 限度は 4GB・6〜8GB・12GB 以上の端末で、ベータの間に段階を追って効く。app-memory-budgets のページには、別の仕組み (Memory Limiter) の例として「4GB の端末で前面 2GB・背面 1GB」とあり、
    エミュレータの status の memMax 2048MB / 1024MB と合う

### 「未読にする」は作れるか

入り口: 世界的に良いとされるチャットアプリには、読んだものを未読に戻す機能がある。このアプリにも Web 版にも無いのは、要らないからか、作れないからか。

- 確かめたこと (2026-12-21、主セッション): Slack の help「View all your unread messages」のショートカットの表に「Mark a message as unread」(Option/Alt + クリック) がある (web-fetch のエージェントが引いた原文の行を読んだ)。
  backend `b31b687` の `UpdateReadTime` (`message.service.ts`) は、今の既読の時刻より前の時刻を 400 で断る (原文を読んだ。送って確かめてはいない)
- 分かったこと: 端末をまたいで揃う形は、クライアントだけでは作れない。Web 版もこのアプリも、受けた既読の時刻が前に戻っていても未読には戻さない (コードを読んだ)。
  サーバーへの相談として docs/SERVER_CHANGES.md の S-11 に選択肢を書いた (レビュー役の指摘で、端末の中だけで持つ案を足した)
- 確かめていないこと: Discord・Telegram・WhatsApp の公式の説明 (Discord は掲示板の投稿しか見つからず、Telegram の FAQ に記述は無く、WhatsApp の FAQ は取得できなかった)

### 「未読の始まりへ」のボタンは、いつ出て、いつ消え、何を見せるか (C-5、D-150)

入り口: UI_PRINCIPLES 7 章の C-5 は「Element X と同じ」と書いていた。D-049 で作ったボタンが本当に同じ考えか、Element X が実際に出しているのかを疑った。
あわせて、未読の始まりがまだ読み込まれていないときに、良いとされるアプリがどうしているかを見た。

- 確かめたこと (2026-12-21、子セッション。raw.githubusercontent.com から原文を取って読んだ):
  - **Element X Android** (`develop` `f5c4cf9`): `TimelineView.kt` の `isJumpToUnreadVisible` は、既読の印 (`TimelineItemReadMarkerModel`) が
    読み込んだ範囲にあれば (`JumpToUnreadState.InWindow`)、それが画面のいちばん上の行より古い側にあるときだけ出す (`jtu.index > lastVisibleIndex`)。
    画面に入るか、通り越して下に隠れると消える。範囲の外 (古い側) にあれば (`OutOfWindow`) 常に出し、押すとその出来事へ飛ぶ (`onFocusOnEvent`、範囲を読み込み直す)。
    範囲の中なら、その行を画面の中ほどへ動かす (`animateScrollToItemCenter`)。
    `TimelinePresenter.kt` では、すべて既読になる (`MarkAllAsRead`、ボタンの長押しのメニューにもある) と隠し、未読の数 (`numUnreadMessages`) が 0 なら外の場合も出さない。
    ボタンは上向きの矢印の丸で、数は出さず、未読の点を付ける (`UnreadIndicatorAtom` の `count = 0`)。
    **ただし、この機能は試験中の機能フラグの裏にある**: `FeatureFlags.kt` の `JumpToUnread` は `defaultValue = { false }`・`isFinished = false`
    (説明は「Show a button to jump to the read marker, plus a count badge on the scroll-to-bottom button…」)。配布版の利用者に出ているかは、フラグの扱い次第で、確かめていない
  - **Signal Android** (`main` `c05596c`): `conversation/v2/ConversationFragment.kt` のボタンは「最下部へ」(未読の数を付ける `setUnreadCount`) と
    「次のメンションへ」(`scrollToMention`) の 2 つで、未読の始まりへ戻るボタンは grep で見当たらなかった (ファイル全体は読んでいない)
  - **Slack**: 公式の help「Manage your Mark as Read preference」(web-fetch のエージェントが原文を読んだ) は、チャンネルを開いたときの位置を 3 つから選ばせる
    (「Start where you left off and mark the conversation as read」「Start at the newest message and mark the conversation as read」
    「Start at the newest message but leave the unseen messages unread」)。未読の始まりへのボタンや、その出し方は、この記事にも「Send, schedule, and draft messages」にも書かれていない
  - **Discord**: 公式の help に説明が見つからなかった (検索で出たのは掲示板の投稿だけ。「Mark As Read」の帯や「Jump To Present」の話で、利用者の投稿なので確かめたことに入れない)
  - **Web 版** (`0653ef7`): `src` を grep して、未読の始まりへ跳ぶ操作は見当たらなかった
- 分かったこと: Element X は「最新から開き、上にある未読の始まりへ跳ぶ」作り。このアプリは D-047 で「未読の始まりに合わせて開く」ので、
  開いた直後には要らず、上へ読み進めた後に戻る (下に隠れたとき) のが主な使い道になる。向きが逆なので、出す条件はそのまま写さない (D-150)。
  範囲の外にあるときに出して読み込み直すのは、Element X と同じにできる
- 確かめていないこと: Element X の配布版でこのボタンが出ているか。Slack・Discord のスマホ版の実際の動き (原文が無い)

## 2026-12-22

### 送信済みメッセージの編集の途中を、良いとされるアプリはどう扱うか (D-153)
- 入り口: 主セッションが「下書きは守っているのに、編集中の本文は守っていないのでは」と疑った。「編集中に戻るを押したら、編集を抜けるもの」という当たり前も疑った
- 確かめたこと (子セッションが raw.githubusercontent.com から原文を取って読んだ。動かしてはいない):
  - **Element X Android** (`develop` `5db2915`、`MessageComposerPresenter.kt`・`MessagesNode.kt`):
    部屋ごとに 1 つの下書きを持ち、種類 (新しい発言・編集・返信) と対象の ID を付ける (`ComposerDraftType.Edit(eventId)`)。画面が `ON_PAUSE` になると保存し、部屋を開くと編集の状態ごと戻す (`applyDraft`)。
    編集に入る前の下書きは別の揮発の置き場に退けておき、編集を抜けると戻す。「戻る」は部屋を出るだけで、編集を抜ける段は無い (`BackHandler` は `MarkAsFullyReadAndExit`)。
    保存を押すと、応答を待たずに入力欄を戻す。編集中に返信へ切り替えると、入力欄を空にする (編集の本文は捨てる)
  - **Signal Android** (`main` `c05596c`、`ConversationFragment.kt`・`DraftViewModel.kt`・`DraftRepository.kt`・`InputPanel.java`):
    打つたびに (間引いて) 本文と `MESSAGE_EDIT` (対象の ID) を下書きとして DB に書き、会話を開くと編集の状態で戻す (`SetEditMessage`)。
    「戻る」で先に閉じるのは、リアクションの選択・検索・複数選択だけで、編集は入っていない (`BackPressedState`)。
    編集に入ると、元の下書きは編集の本文で置き換わる (編集を抜けると入力欄は空)。返信に切り替えると編集を抜けて捨てる。自分の操作で対象を消すと、編集を抜ける
  - **Mattermost** (`main` `a014914`、`edit_post.tsx`): 編集は別の画面。「戻る」は確認なしで閉じる (`onClose`)。保存に失敗すると、画面に残って理由を出す。閉じるときに本文を残す処理は、この画面のコードには見当たらなかった
  - **backend** (`main`、`message.service.ts` の `Edit`): 空白だけ・長すぎる・本文が同じ (「Message is already same」) は 400、無いメッセージは 404、ほかの人のものは 403。対象がほかで変わっていたかは見ない (後の保存が勝つ)
- 分かったこと: Element X と Signal は「離れても編集の状態ごと残す」で揃っていて、「戻る」に編集を抜ける役を持たせていない。残すなら、離れるのを引き止める必要が無い
- 確かめていないこと: どのアプリも動かしていない。Element X・Signal が、対象がほかの端末で変わっていたときに何か知らせるか (読んだ範囲では見当たらなかった)

### 長いメッセージは畳むもの・コピーは全文でよい・届くたびに鳴らすもの、を疑う (次の作業の候補探し、子セッション)

入り口: 「メッセージが 1 件届いたら 1 回鳴らす」という当たり前を疑い、通知をまとめて届ける実験 (心理学) から入った。続けて、届いたものを読む・使う側の当たり前
(「長文は畳む」「コピーは本文まるごと」) も疑った。コードを読むうちに見つけた「畳む」が、いちばん大きかった。
このアプリの値は main `bf064d7` で、使い捨ての Robolectric のテスト (sdk 35、幅 400dp・高さ 860dp、文字の描画は NATIVE。コミットしていない) を動かして出した。
ほかのアプリはソースを取って読んだだけで、動かしていない。

**候補 1: 縦に長いメッセージの畳み方 (いちばん勧める、見立て)**

- 確かめたこと (このアプリ):
  - 畳む条件は「500 文字超、または改行 6 個以上 (7 行以上)」(`MessageParser.isLong`)。改行が条件に当たると、見せるのは **先頭の 10 文字だけ** (`MessageItem.kt` の `LongText`)。Web 版 `0653ef7` の `LongTextDisplay.tsx` と同じ値
  - 7 行の買い物リスト (「買うもの:」と 6 品、23 文字) は「買うもの:・牛乳・卵…」と「長文メッセージを展開する」になり、行の高さは 152dp。畳まない 6 行は 123dp、7 行の本文だけなら 140dp。
    **畳んだほうが、全文を出すより高い** (名前の行の無い続きの行で比べた)
  - 501 文字の改行なしは、畳むと 192dp、本文だけなら 440dp。こちらは場所の節約になっている
  - 先頭がメンションで 7 行のメッセージは、10 文字で切るとメンションの記法が壊れ、名前ではなく `@<0193a5b2…` と ID が出る (UUID の形の ID を入れて動かした)。100 文字で切る側も、記法の途中に当たれば同じになる作り (コードを読んだ)
  - 全文は別の画面 (Dialog) で開く。読むたびに「押す・読む・閉じる」が要る
- 確かめたこと (ほかのアプリ):
  - Signal Android (`c05596c`、`MessageRecordUtil.kt`・`V2ConversationItemTextOnlyViewHolder.kt`): 1000 文字を超えたら切り、「続きを読む」にあたるリンクを付ける。ふつうの表示に行数の上限は無い
  - Mattermost のスマホ版 (`f6a0141`、`message.tsx`): 描いた高さが画面の高さの 50% + 54 を超えたときだけ畳み、その場で開く
  - Zulip の Web 版 (`b0ed563`、`condense.ts`): 高さで決める。既読は画面の 65%、未読は画面のほぼ全体まで見せる (どちらも下限は 35em)
  - Element X Android (`5db2915`): 本文の部品の周りに、行数の上限や「もっと見る」は見当たらなかった (grep)
- 利用者が感じること: 7 行以上の予定・手順・一覧・箇条書きが、押さなくても流れの中で読める。メンションで始まる連絡が ID に化けない
- 起きる見込み (見立て): 高い。7 行はふつうの連絡で届く長さ。実際の本文の行数の分布は見ていない
- 大きさ (見立て): 小さい。`LongText` と `isLong` と、そのテスト。文字数や改行の数ではなく描いた高さで決め、切るのは文字ではなく行 (`maxLines`) にすれば、記法も壊れない。その場で開くかは作るときに決める。
  気をつけること: 行の高さが変わるので、未読の始まりに合わせる位置・一覧のスクロールの性能
- サーバー側の変更: 要らない。Web 版と見え方が変わる (Web 版に同じ直しを勧めるかは別の話)

**候補 2: 本文の一部だけを選んでコピーする**

- 確かめたこと (このアプリ): 本文は選べない `Text` で、`SelectionContainer` を使うのはパスワードのリセットの表示 (`Members.kt`) だけ。長押しのメニューは「本文をコピー」(全文) だけで、長文を開いた画面でも選べない
- 確かめたこと (ほか): Web 版の本文には、選択を止める指定が見当たらない (`select-none` はリアクションだけ)。ブラウザの既定で選べる見込みで、そうなら Web 版にできてこのアプリにできないことになる。
  Signal Android は、長文の画面で選べる (`LongMessageFragment.java` の `setTextIsSelectable(true)`)。Mattermost のスマホ版で選べるのは表のセルだけ (`markdown.tsx`)、
  Zulip のスマホ版 (`e822dcf`) のメニューは全文のコピーだけで、「どのアプリにもある」機能ではない。
  Android の公式の説明「User interactions」は、選べるようにするには `SelectionContainer` で囲むと書く
- 利用者が感じること: 住所・番号・コマンド・合言葉だけを取り出せる。今は全文をコピーし、別の所に貼って削る
- 起きる見込み (見立て): 中くらい。毎日ではないが、要るときに代わりの手が面倒
- 大きさ (見立て): 小さい。一覧の行は長押しがメニューなので、そのままは選べない。メニューに「文字を選択」を足して選べる画面を開くのが素直で、長文の画面も同じ部品で選べるようになる
- サーバー側の変更: 要らない
- 実装した (D-163)。そのとき Telegram・Element X の原文も読んだ (D-163 に書いた)

**候補 3: 続けて届いた通知を、1 件ごとに鳴らさない**

- 確かめたこと (このアプリ): 同じチャンネルへ 4 件続けて `Notifier.post` すると、4 回とも `FLAG_ONLY_ALERT_ONCE` が付かず、重要度は HIGH。届くたびに鳴る・振動する設定になっている。
  鳴らさないのは、通知から送った自分の返信だけ (`setSilent`)
- 確かめたこと (ほか):
  - Android の公式の説明「Create a notification」(補助のエージェントが開いて引用した): 8.1 からは、アプリの通知の音は 1 秒に 1 回まで。更新で鳴らしたくなければ `setOnlyAlertOnce()`
  - Signal Android (`NotificationFactory.kt`): 同じ会話では、前に鳴らしてから 5 秒、グループは 20 秒は鳴らさずに更新する。自分へのメンション・返信は、グループでも 5 秒。別の端末を 1 分以内に使っていたら、通知を遅らせる (`DefaultMessageNotifier.kt`)
  - Element X Android (`NotificationCreator.kt`): 新しい発言が無い更新などは鳴らさない。時間で間引く処理は、通知の部品を grep した範囲では見当たらなかった
  - Slack の help「Guide to Slack notifications」(同じエージェント): スマホへの通知を、すぐ・パソコンを使わなくなったら・さらに遅らせて、から選べる
  - 実験 (Fitz ほか 2019、237 人。Duke 大学の要旨、同じエージェント): 1 日 3 回にまとめると集中・気分が良くなり、通知を全部止めると不安が増えた。**ただし 1 日 3 回の話で、数秒の間引きの効果の根拠にはならない**
  - Android の「通知のクールダウン」(続く通知の音を下げる) は報道の (要約) だけ。Android 16 の動作変更のページには書かれておらず、原文は見つからなかった
- 利用者が感じること: 短い文を続けて送る人がいても、ポケットの中で何度も震えない
- 起きる見込み (見立て): 人による。サーバーの既定は「メンションと返信だけ」なので、よく起きるのは「すべての新着」にした人
- 大きさ (見立て): 小さい。`Notifier.post` でチャンネルごとに最後に鳴らした時刻を持つ。覚えはメモリなので、プロセスが作り直されると 1 回多く鳴る。
  パソコンを使っている間は遅らせる案は、サーバーが使用中かを知らせないと正しく作れない見込みで、この候補には入れない
- サーバー側の変更: 要らない (間引きだけなら)

**候補にしなかったもの**: 動画・音声の添付をアプリの中で再生すること。今は押すと「ダウンロード」フォルダーに保存され、再生は別のアプリになる (コードを読んだ)。Web 版も画像以外は保存だけ。
部品 (Media3 など) で配布版が大きくなる見込みで、上の 3 つより大きい作業。

**確かめていないこと**: 実機での見え方・鳴り方。本番のメッセージの長さと、続けて届く頻度。Slack・Discord が長いメッセージを畳むか (Slack の help「Send and read messages」には書かれていなかった。Discord は公式の説明を見つけていない)

## 2026-12-23

### 自分宛ての発言を、いつ「見た」ことにするか (D-167)
- 入り口: 「チャンネルを開いたら、そのチャンネルのメンションは読んだことになる」を疑った
- 確かめたこと (子セッションが原文を読んだ。動かしてはいない):
  - **Web 版** (`0653ef7`): 読み込んだ発言の部品が置かれたとき (`onMount`)。開いているチャンネルに届いたものは、読み込み済みなら受信箱に入れずに既読を送る。端末の通知を出すかだけは前面かを見る
  - **Telegram Android** (`4a0740d`、`ChatActivity.java`): 行を一覧に置いたときに `markMentionMessageAsRead` をメンションごとに呼ぶ (音声・丸い動画を除く)。残りは別のボタンの件数に出る
- 確かめていないこと: 行を置く瞬間が、画面に見える直前か見えた後か。Slack・Discord・Element (調べていない)

### 上を読んでいる間に届いた新着を、良いとされるアプリはどう知らせるか (D-164)
- 入り口: 「『最新へ』のボタンに件数が付くのは当たり前」を疑った。件数か点か、何を数えるか、自分宛てを分けるか
- 確かめたこと (子セッションが raw.githubusercontent.com から原文を取って読んだ。動かしてはいない):
  - **Signal Android** (`c05596c`、`ConversationFragment.kt`・`ConversationRepository.kt`・`MessageTable.kt`・`ConversationScrollToView.java`):
    最下部へのボタンに、会話の未読の件数を付ける (999 を超えると「999+」)。届いた分だけでなく、データベースの未読すべて。ボタンは 5 行以上離れると出る。
    自分宛てのメンションは、件数の無い別のボタンで、そこへ跳ぶ
  - **Telegram Android** (`4a0740d`、`ChatActivity.java`): 同じく未読の件数。届くと足し、見えた分を引き、最下部で 0 にする。足すときに除くのは広告だけで、システムメッセージを除く条件は、足す所には見当たらなかった。
    メンション・リアクションは別のボタンと件数
  - **Element X Android** (`608f229`、`TimelineView.kt`・`TimelinePresenter.kt`・`FeatureFlags.kt`): 件数でなく点。ほかの人の新しい出来事が届くと付き、最下部で消える。
    機能フラグ `JumpToUnread` の裏にあり、既定は無効。フラグの説明には「count badge」とあるが、描いているのは点
  - **Mattermost** (`2b39385`、`more_messages.tsx`): 向きが逆で、上に残る未読を「N new messages」の帯で出す
  - **Rocket.Chat** (`66cefaf`、`NavBottomFAB.tsx`): 下向きの矢印だけ
- 確かめていないこと: Discord・Slack (Discord は公式の説明を検索したが、利用者の投稿しか見つからなかった。Slack は調べていない)。どのアプリも実際の画面

### テストが通ればスマホでも同じ・本文は文字である・押せないなら待つもの・写真は 1 枚ずつ並べるもの、を疑う (次の作業の候補探し、子セッション)

入り口: 「JVM のテストが通っているなら、スマホでも同じ答えになる」という当たり前を疑い、言語の部品 (正規表現) が JVM と Android で別物であることから入った。
次に「発言には本文がある」を疑い、写真だけの発言を追った。そこから、写真を送る側 (待つ) と見る側 (並び方) も見た。

このアプリの値は main `697e77e` で、使い捨ての Robolectric のテスト (sdk 35、幅 400dp・高さ 860dp、偽のサーバー。コミットしていない) を動かして出した。
ほかのアプリはソースを取って読んだだけで、動かしていない。版は Signal Android `c05596c`・Mattermost のスマホ版 `2b39385`・Element X Android `eb9a1d9`・Web 版 `0653ef7`・backend `ab702f7`。

**候補 1: 日本語のすぐ後ろに書いた URL が、スマホではリンクにならない見込み (不具合。いちばん勧める、見立て)**

- 今の動き: URL を拾う正規表現 (`MessageParser.URL`) は、先頭が `\b` (語の境い目)。`\b` が何を語の文字とみなすかが、動かす場所で違う
  - 確かめたこと (JVM 21・Bun で動かした): 「詳細はhttps://example.com/a」から URL を拾う。Web 版の式も同じ `\b` で、JavaScript なので拾う
  - 確かめたこと (Android が使う部品 ICU4C を、手元の Linux の ICU 74 で直接呼んだ。式と旗はアプリと同じ): **拾わない**。
    直前がひらがな・カタカナ・漢字・「ー」・英数字なら拾わず、空白・改行・「：」「。」「「」「→」・絵文字なら拾う
  - 確かめたこと (原文): Android の `Pattern` の説明 (補助のエージェントが開いて引用した) に、Android 2.3 から正規表現の中身は ICU4C で、「Unicode character classes are always used」とある。
    ICU の説明では、`\w` は `\p{Alphabetic}` などを含み、`\b` はその境い目。AOSP の main の `Pattern.java` と `PatternNative.cpp` でも、ICU の `RegexPattern` に渡し、`\b` の決まりを変える旗 (`UREGEX_UWORD`) は足していなかった
  - 手元と CI の JVM のテスト (Robolectric も、正規表現は JVM のもの) では見つからない。今のテストは空白の後の URL だけを見ている
- 良くなること: 「資料はhttps://…」のように空白を入れずに書いた URL が押せる。今は、サーバーの作る URL のプレビューが出ればそれを押せるが、
  プレビューの無いページ (ログインが要る・LAN の中・説明が取れない) では、本文をコピーして削るしかない
- 起きる見込み (見立て): 高い。日本語では空白を入れずに続けて書くのがふつう。本番の本文は見ていない
- 同じ原因: `:code:` を絵文字に変えない範囲 (D-118) もこの式で決めているので、日本語に続く URL の中の `:code:` は変えられ、送る URL が壊れうる (コードを読んだだけ。まれとみる)
- 直し方のあらまし: `\b` を「直前が ASCII の英数字・`_` でない」(`(?<![A-Za-z0-9_])`) に替える。JavaScript・JVM 21 の `\b` と同じ意味になり、ICU でも日本語の後ろを拾い、`wwhttps://` は拾わないことを ICU 74 で確かめた
- 大きさ (見立て): とても小さい (1 行)。JVM のテストでは直す前も通ってしまうので、e2e (配布版をエミュレータで動かす) に、日本語に続く URL が押せることを 1 つ足すのが本筋
- 不確かなところ: Android の実機・エミュレータでは動かしていない。作業の始めに、直す前の e2e で起きることを確かめる。Android の版ごとの ICU の違い (`\w` に仮名・漢字が入るのは古くからの決まりなので、変わらない見立て)
- サーバー側の変更: 要らない

**候補 2: 写真・ファイルだけの発言が、通知・引用・「通知」の一覧で空白になる (不具合・見落とし)**

- 今の動き:
  - 確かめたこと (動かした): 端末の通知は、名前の横の本文が空の文字になる。返信の引用は、写真への返信だと名前だけで本文が空。「通知」の一覧の行も本文が空
  - 読んだだけ: 返信を書くときの帯 (「alice へ返信: 」で終わる)・メッセージのリンクの埋め込み・削除の確かめの窓も、同じく本文だけを見ている。前面にいるときの画面内の知らせとプッシュ通知も、本文を同じ作りで渡す
  - ホームの行 (D-105) は「[画像]」「[ファイル] 名前」「[画像 3 件]」と出し、長押しのメニューも添付の名前を出す (どちらも読んだだけ)。同じアプリの中で揃っていない
- ほかのアプリ (原文):
  - Signal Android (`ThreadBodyUtil.java`): 通知とホームの行に同じ関数を使い、写真・動画・ファイルなどを絵文字と言葉で出す。本文があれば絵文字の後に本文を続ける
  - Element X Android (`DefaultNotifiableEventResolver.kt`): 画像の通知は画像そのものを付ける。付けられなければ `bestDescription` (中身は追っていない)
  - Web 版: 返信を書くときの帯と、リンクの埋め込みに「○件の添付ファイル」と出す。この 2 か所は、Web 版にできてこのアプリにできていない
- 良くなること: 通知を見て「写真が来た」と分かり、どの写真への返信かの手がかりが付く。今は、通知が壊れているように見える
- 起きる見込み (見立て): 高い。写真だけを送るのも、写真に返信するのもふつうの使い方。失うものは小さい (開けば見える)
- 直し方のあらまし: `ChatStore.previewOf` の、添付を言葉にするところを 1 つの関数に出し、上の全部から使う。通知の写真そのものを出すのは、認証つきの画像を通知へ渡す作業が増えるので、分けて後にする
- 大きさ (見立て): 小さい。サーバーは、WebSocket の新着・受信箱の知らせ (`getSingleWithFiles`) にも添付の情報を入れている (backend の原文)。
  プッシュの中身には入っていないが、アプリは通知の前にメッセージを取り直している (`PushLookup`) ので、その添付を使える
  ただし、受信箱をまとめて読み込む `GET /message/inbox` は添付の情報を返さない (実装のときに `inbox.query.ts` を読んで分かった)。「通知」の一覧では、本文が空の行だけメッセージを取り直した (D-170)
- 不確かなところ: プッシュで取り直しが 3 秒に間に合わなければ、添付かどうか分からない (本文が空なら「添付ファイル」とだけ出す、で足りる見立て)。返信元の引用に小さい写真まで出すかは、作るときに決める
- サーバー側の変更: 要らない

**候補 3: 写真のアップロードが済む前に、送信を押せるようにする**

- 今の動き (動かした): 添付が 1 つでもアップロード中の間、送信のボタンは押せない。済むと押せるようになる。写真を選んで文を打ち終えても、済むまで画面を見て待つ。
  離れてもアップロードは続く (D-130) が、送るには戻って押す必要がある
- ほかのアプリ (原文): Mattermost と Web 版は、このアプリと同じく済むまで送れない。Element X (`AttachmentsPreviewPresenter.kt`) は、送るを押すと準備が済むのを待って自分で送り、
  送るところは画面を閉じても続く。「どのアプリにもある」機能ではない
- 良くなること: 押したら画面を閉じてよい。遅い回線・大きいファイルほど効く。速い回線では差が小さい
- 起きる見込み (見立て): 中くらい。写真を送るたびに通るが、待つ長さは回線しだい (本番の時間は測っていない)
- 直し方のあらまし: 押したときに、本文・添付・返信先を入力欄から外して「送信中」として見せ、アップロードが全部済んだら今の送信の道に渡す。1 つでも失敗したら、今の `Drafts.failSend` の道で入力欄に戻す
- 大きさ (見立て): 中くらい。4 つの中でいちばん気をつける
- 不確かなところ: **待っている間にアプリが終わると、本文を失うおそれがある** (添付はメモリだけ、D-130)。送れるまで本文を端末の下書きに残す作りが要る。
  待つ間に次の発言を送ったときの順番、電波待ち (#36) とログアウトとの重なりも決める必要がある
- サーバー側の変更: 要らない

**候補 4: 何枚かの写真を、並べて小さく出し、大きく開いたら横へめくれるようにする**

- 今の動き:
  - 確かめたこと (動かした): 正方形の写真 5 枚の発言は、1 枚 320dp で縦に並び、行の高さは 1667dp。高さ 860dp の画面の約 2 枚分をスクロールして通り過ぎる
  - 読んだだけ: 大きく開いた画面 (`ImageViewer`) が受け取るのは 1 枚だけ。次の写真を見るには、閉じる・スクロールする・押す、の繰り返しになる
- ほかのアプリ (原文):
  - Signal Android (`AlbumThumbnailView.java`): 2〜5 枚を枚数ごとの決まった並べ方で 1 つの枠に収め、6 枚からは最後の枠に残りの数を出す
  - Mattermost (`files.tsx`): 横 1 列に 4 枚まで並べ、残りは数で出す。押すと、その発言の添付全部を渡して開く
  - Web 版 (`FilePreview.tsx`): 1 枚ずつの部品で、高さは最大 52〜64 (Tailwind の単位。約 208〜256px)。このアプリより低い
- 良くなること: 写真の多い発言の前後の会話が近くなり、写真を続けて見られる
- 起きる見込み (見立て): 何枚もまとめて送る人がいるかによる。1 枚だけの発言では何も変わらない。本番の枚数の分布は見ていない
- 大きさ (見立て): 中くらい。並べ方と、めくる (拡大中の指の動きとの取り合い) は、2 つの PR に分けられる
- 不確かなところ: 画像の大きさが分かる前に枠を決められるので、読み込みで一覧が跳ねる所はむしろ減る見立て。小さい枠では縦長の写真の端が切れる
- サーバー側の変更: 要らない

**勧める順 (見立て)**: 1 → 2 → 4 → 3

- 1 は、1 行の直しで、書いた人にも読んだ人にも毎日のように効きうる。ただし先に e2e で起きることを確かめる
- 2 は、起きることを動かして確かめてあり、小さい。通知・引用・一覧の 3 つが一度に良くなる
- 4 を 3 より先にするのは、3 は失敗したときに失うもの (本文) が大きく、比べたアプリでも分かれているため。遅い回線の利用者が多いと分かれば逆になる

**調べて外した案**

- 送る前の添付に小さい写真を出す: 今は名前と大きさだけ (名前だけなのは動かして見た)。Web 版と Mattermost は写真を出す。選び間違いに気づけるが、選ぶ画面で一度見ているので、上の 4 つより得が小さいとみた。候補 3 か 4 を作るときに合わせて考える
- 返信元が編集・削除されても、引用が前のまま残る (`rememberMessage` は一度取ると取り直さない。読んだだけ): 起きる見込みが低く、失うものも小さい
- 検索の結果が 0 件のとき何も出ない (読んだだけ。`SearchScreen`): 小さい直しで、単独の候補にするほどではない。検索を触るときに一緒に直せる

**確かめていないこと**: 4 つとも、実機とエミュレータでの動き。本番で、日本語に続く URL・写真だけの発言・何枚もの写真がどれくらいあるか。
Discord・Slack・Telegram が同じ場面でどうしているか (見ていない)

## 2026-12-24

### 戻れば元の場所・検索は 1 ページ目で足りる・跳んだら行きっぱなしでよい・ファイルは保存するもの、を疑う (次の作業の候補探し、子セッション)

入り口: 「前の画面へ戻れば、離れたときのままになっている」という当たり前を疑った。`Root.kt` にも「画面ごとに状態 (スクロール位置など) を保つため、キーを付けて描く」と書いてあるが、
`key` だけでは、画面から外れた状態は残らない。そこから、行き来の途中 (検索から開いて戻る・引用から跳んで戻る) と、一覧の続き・ファイルを開くところを順に見た。

このアプリの値は main `952e928` で、子セッションが使い捨ての Robolectric のテスト (sdk 35、幅 400dp・高さ 860dp。コミットしていない) を動かして出した。候補 1・3 は偽のサーバーで `Root` ごと、
候補 2 の落ち方は手元で動かした本物の backend `ab702f7` につないだ。ほかのアプリはソースを取って読んだだけで、動かしていない。
版は Signal Android `c05596c`・Telegram Android `4a0740d`・Element X Android `b77ba32`・Mattermost のスマホ版 `0c1c7f3`・Web 版 `0653ef7`。

**候補 1: 戻ったときに、離れたときの位置・検索の結果を残す (いちばん勧める、見立て)**

- 今の動き (動かした。幅の狭い 1 ペイン):
  - **ホーム**: 30 チャンネルで下までスクロールし (c26〜c39 が見える)、c35 を開いて戻ると、一番上 (c10〜c18) に戻っている。この画面の高さで見えるチャンネルは、一番上では 9 個
  - **検索**: 語を打ち、結果を 1 つ開いて戻ると、語も結果も消え、空の入力欄に戻る。2 件目を見るには打ち直し
  - **チャンネル**: 上へ読み進めて (発言 73〜84) からチャンネル情報を開いて戻ると、最新 (108〜119) に戻っている
  - **検索から開いたチャンネル**: 「最新へ」で最新へ移った後でも、チャンネル情報を開いて戻ると、検索で跳んだ古い発言 (24〜32) へもう一度跳ぶ
  - **通知の一覧**: 「チャンネル別」にして 1 件開いて戻ると、「日付別」に戻っている
- 読んだだけ: チャンネル一覧・メンバーの絞り込みの語と位置も、同じ作りなので消える見込み。2 ペイン (幅 600dp 以上) のホームは、チャンネルを開いても画面に残るので位置は消えない見込み
- ほかのアプリ (原文): Mattermost の検索は、語と結果を画面の状態に持ち、消すのは利用者が消す・やめるを選んだとき (戻ったときに画面が残っているかまでは追っていない)。
  Compose の `SaveableStateHolder` の説明は、画面の履歴にあって今は描いていない画面のスクロール位置などを残すためのもの、と書く
- 良くなること: 下の方のチャンネルを順に見ていける。検索の結果を 1 件ずつ見比べられる。読んでいる途中でチャンネル情報を見ても、続きから読める
- 起きる見込み (見立て): 高い。ホームは、参加チャンネルが 1 画面 (約 9 個) に収まらない人なら、下の方を開いて戻るたびに起きる。検索は、結果を 2 件以上見るたびに起きる。失うものは小さい (手間) が回数が多い
- 直し方のあらまし: `Root` の `key(...)` を `SaveableStateHolder.SaveableStateProvider(...)` に替える。**試しに 1 か所を替えて動かすと**、ホームの位置・チャンネルの位置・「チャンネル別」は戻った (試しは捨てた)。
  直らなかったのは 2 つで、別に手を入れる: 検索 (状態が `remember` で、結果の一覧も持つ場所が要る) と、跳び直し (跳び終えたことを覚えていない)
- 大きさ (見立て): 中くらい。1 PR 目でホーム・通知・チャンネル、2 PR 目で検索に分けられる
- 不確かなところ:
  - 履歴から外した画面の状態は捨てる必要がある。残すと、次に開いたチャンネルが前の位置から始まり、未読の始まりに合わせる動き (D-165 など) と食い違う
  - チャンネルを離れると履歴を最新 60 件に詰める (`KEEP_WHEN_LEFT`)。それより上を読んでいたときに、どこへ戻るかは試していない
  - 離れている間に新着が来たときの既読・新着の件数 (D-162・D-164) との重なり。2 ペインは試していない (`movableContentOf` との組み合わせ)
- サーバー側の変更: 要らない

**候補 2: 検索の「さらに読み込む」で落ちるのを直す (不具合)。続けて、当たった所を見せる**

- 今の動き:
  - 動かした (本物の backend): 同じ語の発言を 35 件入れて検索し、1 ページ目 (30 件) が出た後に、その語の発言を 1 件足してから「さらに読み込む」を押すと、
    **例外が出る** (`IllegalArgumentException: Key "…" was already used`。一覧の描画の中で投げられるので、スマホではアプリが落ちる見込み)。足さなければ出ない
  - 理由: サーバーのページは先頭から数える (`offset`) ので、1 件増えると境い目がずれ、30 件目がもう一度届く。アプリは重なりを除かずに足し、ID を一覧のキーにしている。
    Web 版は同じ理由を注釈に書いて、ID で除いている (原文)
  - 動かした: 当たった語が本文の 11 行目にあると、結果の行には先頭の 4 行だけが出て、なぜ当たったか分からない。当たった所の印も無い
- ほかのアプリ (原文): Signal は、当たった所の少し前から切り出し (`SearchRepository.makeSnippet`)、語に印を付ける (`ConversationListItem`)。Mattermost は、当たった語の型を結果の行へ渡している
- 良くなること: 検索の途中で落ちない。開かなくても、探していたものか分かる
- 起きる見込み (見立て): 落ちるほうは低〜中。語での検索では、間に同じ語の発言が来たときだけ。ただし「投稿を検索」「このチャンネルを検索」は語なしで最新順に出すので、
  活発な人・チャンネルでは、間に 1 件発言があるだけで同じ形になる (この形は動かしていない)。当たった所が見えないほうは、長い発言が当たるたび
- 失うもの: 検索の結果と、いた画面。打ちかけの下書きは端末に残る
- 直し方のあらまし: 落ちるほうは、足すときに ID で除く (1〜2 行とテスト)。見せるほうは、当たった行の前後を切り出して語に印を付ける。0 件のときの「見つかりませんでした」(2026-12-23 に外した案) も一緒に足せる
- 大きさ (見立て): 落ちるほうはとても小さい。見せるほうは小さい。目的が違うので PR は分ける
- 不確かなところ: 古い順でも、間に消されると 1 件抜ける (落ちはしない)。サーバーの当たり判定は保存した文字 (`@<ID>` など) に対してなので、見えている文に語が無いことがある。そのときは今までどおり先頭から出す
- サーバー側の変更: 要らない (ID を起点にしたページなら、ずれも抜けも無くなるが、必須ではない)
- 実装した (落ちるほうは D-177、見せるほうは D-184)

**候補 3: 引用から跳んだ後、読んでいた所へ戻れるようにする**

- 今の動き (動かした): 発言 88〜99 を読んでいて、90 の引用 (発言 10) を押すと、0〜11 へ跳ぶ。そこから戻る手段は「最新へ」だけで、押すと 108〜119 に行き、読んでいた 88〜99 は通り過ぎる。
  「戻る」を押すと、チャンネルを出てホームに行く
- 読んだだけ: 本文の中の同じチャンネルへのリンク・ピン留めの一覧から跳んだときも、同じ `jump` を通る
- ほかのアプリ (原文):
  - Telegram Android: 跳ぶときに元の発言を覚え (`returnToMessageId`)、下向きのボタンを押すと、最新ではなくまず元の発言へ戻る。ボタンが要らない位置まで来たら忘れる
  - Signal・Element X: 引用の処理と下向きのボタンの周りを grep した範囲では、元へ戻す処理は見当たらなかった。「どのアプリにもある」機能ではない
- 良くなること: 引用の元を確かめて、すぐ会話の続きに戻れる。今は、最新から上へ読み直して探すことになる
- 起きる見込み (見立て): 中くらい。最新のあたりを読んでいるときは「最新へ」で足りるので、困るのは未読がたまった所や昔の会話を読んでいるとき
- 直し方のあらまし: `jump` の前に、押した行 (か見えている発言) を覚え、「最新へ」の上に「元の位置へ」を出すか、Telegram と同じく「最新へ」の 1 回目をそこへ向ける。
  見立てでは別のボタンのほうがよい (「新着 3」(D-164) と役が混ざらない)
- 大きさ (見立て): 小さい〜中くらい。跳ぶ処理・読み込み直しは今のものを使える
- 不確かなところ: 右下に「未読の始まりへ」「最新へ」と 3 つ並ぶことがある。端末の「戻る」で元へ戻す案もあるが、チャンネルを出たい人を引き止めるので勧めない
- サーバー側の変更: 要らない

**候補 4: ファイルは、押したらその場で開く (Android 8・9 で保存できない見込みの直しを含む)**

- 今の動き (読んだだけ): PDF などのファイルを押すと、端末の「ダウンロード」へ保存を始め、「ダウンロードを開始しました」と出る。中を見るには、通知の欄か別のアプリから開く。見るだけでもファイルが残る
- **Android 8・9 では、保存が断られる見込み** (原文を読んだだけ):
  AOSP の `DownloadProvider.java` (`oreo-release`・`pie-release`) は、共有の「ダウンロード」への保存に `WRITE_EXTERNAL_STORAGE` の許可を求め、無ければ `SecurityException` を投げる。
  アプリの `AndroidManifest.xml` に、この許可は無い (ビルドした manifest も見た)。アプリは例外を受けて「ダウンロードできません: …」と出すので、落ちはしない。
  大きく開いた写真の「保存」も同じ処理を通る。`android10-release` では、「ダウンロード」のような共有フォルダーなら許可は要らない。minSdk は 26 (Android 8)
- ほかのアプリ (原文): Element X は、取ってきたファイルをほかのアプリで開く (`ACTION_VIEW`) 操作と、保存・共有を別に持つ。Mattermost は、押すと取ってきてそのまま見せる。Web 版は保存のボタンだけ
- 良くなること: 「資料を送りました」の PDF が、1 回押すだけで読める。Android 8・9 でも見られる
- 起きる見込み (見立て): 中くらい。写真以外のファイルがどれくらい送られるかによる (本番は見ていない)。Android 8・9 の利用者がいるかは分からない
- 直し方のあらまし: ファイルの行を押したら、共有 (`ShareFiles`) と同じ作りで一時の場所へ取ってきて `ACTION_VIEW` で開く。右端のボタンは今までどおり保存。開けるアプリが無ければ保存に回す。
  Android 9 までの保存は、許可を `maxSdkVersion="28"` で足し、押したときに求める (28 より上の人には何も出ない)
- 大きさ (見立て): 小さい〜中くらい。2 つの PR に分けられる (開く・Android 9 までの保存)
- 不確かなところ: 大きいファイルを取ってくる間の見せ方 (進み具合・やめる) が要る。保存の不具合は、作業の始めに API 28 のエミュレータ (`e2e.yml` の手動実行) で起きることを確かめる
- サーバー側の変更: 要らない

**勧める順 (見立て)**: 2 の落ちる直し → 1 → 4 → 3 → 2 の残り (当たった所を見せる)

- 2 の落ちる直しは 1〜2 行で、本物のサーバーで起きることを確かめてあるので、先に済ませる。得の大きさでは 1 がいちばん大きい
- 1 は、起きることも、直し方の中心が効くことも動かして確かめてあり、毎日の行き来に効く
- 4 を 3 より先にするのは、Android 8・9 で「できない」ことが含まれる見込みで、比べた 2 つのアプリも開く形で揃っているため。確かめて起きなければ、3 と同じくらい
- 2 の残りは、1 (検索の結果が残る) が入れば、開いて確かめる手間が減るので急がない

**調べて外した案**

- その場でカメラで撮って送る: 添付のメニューは「写真・動画」「ファイル」だけ (読んだ)。カメラのアプリで撮ってから選べば送れるので、上の 4 つより得が小さいとみた
- 複数行のコード (3 つのバッククォート) の表示: Web 版も 1 行のコードだけ (本文の記法に見当たらない)。アプリだけで足すと、同じ発言が 2 つで違って見える
- ホームの未読だけの絞り込み: UI_PRINCIPLES.md 7 章に既に案がある。1 が入れば、下の方の未読を順に開く手間はまず減る

**確かめていないこと**: 4 つとも、実機とエミュレータでの動き。候補 2 の例外でアプリが実際に終わるところ (JVM のテストで例外が出たところまで)。候補 4 はどれも動かしていない。
本番で、参加チャンネルが 1 画面に収まらない人・検索を使う回数・ファイルの数・Android の版がどうなっているか。Discord・Slack が同じ場面でどうしているか (見ていない)

### ログインは続くもの・返信先は本文と一緒に残るもの・断られたら理由が読めるもの・通知は文字で足りる、を疑う (次の作業の候補探し、子セッション)

入り口: 「一度ログインしたら、使っているかぎりログインしたまま」という当たり前を、久しぶりに開いた人の目で疑った。サーバーの期限を読むと、久しぶりの人だけでなく、毎日使う人にも当たる話だった。
そこから、入り直す人・初めて入る人が見る文、書いている途中で確かめに離れる人、通知だけを数秒見る人の順に見た。

このアプリの値は main `39049eb` で、子セッションが使い捨ての Robolectric のテスト (sdk 35、幅 400dp・高さ 860dp、偽のサーバーで `Root` ごと。コミットしていない) を動かして出した。
サーバーの値は、手元で動かした本物の backend `ab702f7` に curl で問い合わせた。ほかのアプリはソースを取って読んだだけで、動かしていない。
版は Signal Android `c05596c`・Element X Android `b77ba32`・Mattermost のスマホ版 `0c1c7f3`・Web 版 `0653ef7`。

**候補 1: ログインの期限が切れても、書いたものを失わず、理由が分かり、すぐ続けられるようにする (いちばん勧める、見立て)**

- 今の動き (サーバー、動かした):
  - ログインの期限は、ログインから 14 日 (DB の `Token.expiresAt`。作った行を見た)。**使っても延びない**: 期限を約 40 秒後に書き換えて 3 回使うと、毎回 200 と 15 日先の `Set-Cookie` が返るが、
    DB の期限は変わらず、過ぎると 401 (`Invalid token`) になった。`src` に `expiresAt` を書き直す所は無い (grep)
  - つまり、Cookie だけが延び、サーバー側の期限は延びない。わざとか抜けかは、サーバーの作者に確かめていない。期限の確かめは 2026-08-16 の `ef207c4` (#128) から
  - `docs/SERVER_CHANGES.md` の S-5 の「Cookie の期限は 15 日で、使うたびに延長される」は、Cookie だけを見ればそのとおりだが、ログインが続くという意味では誤り (直した。サーバー側の選択肢は S-13・#343)
- 今の動き (アプリ、動かした): チャンネルを開き、書きかけの下書きと、電波待ちの送信待ち 1 件がある状態で背面に回し、期限を切ってから、通知を押した形で前面に戻すと、
  - ログイン画面に変わる。**なぜ出されたかは書かれていない**。ユーザー名の欄も空
  - **下書き・送信待ち・前回の内容 (スナップショット) が消える**
  - 同じ人で入り直すと、通知の発言ではなくホームに出る。チャンネルの行の「最後の発言」も空になる
- 読んだだけ: 編集の途中 (D-153)・添付・アップロード待ちの発言 (D-173) も同じ所 (`AppGraph.signOutLocal`) で消える。端末のプッシュの登録も解くので、入り直すまで通知は届かない。
  期限が切れてからアプリを開くまでは、通知は届くが、通知からの返信は 401 で「返信を送れませんでした」になり、打った文は残らない見込み
- ほかのアプリ (原文):
  - Mattermost: 期限の時刻に、端末の通知「Session Expired」「Please log in to continue receiving notifications…」が出るよう予約しておく (`scheduleExpiredNotification` の `fireDate`)。手元のデータは消す側 (`terminateSession`) を呼ぶ
  - Element X: 認証の失敗ではセッションの記録を消さず「無効」の印を付け (`isTokenValid = false`)、どのアカウントか・考えられる理由を並べた専用の画面 (`SignedOutView`) を出す
- 良くなること: 書いたものが消えない。「期限が切れたので入り直してください」と分かり、パスワードだけで元の場所に戻れる
- 起きる見込み (見立て): 高い。サーバーの作りどおりなら、全員が 14 日に 1 回。ただし本番のサーバーがこの版で動いているかは確かめていない。そのとき下書きや送信待ちがある人だけが、文を失う
- 失うもの: 下書き・編集の途中・送信待ち (まだ送れていない発言)。4 つの候補でいちばん大きい
- 直し方のあらまし (アプリだけでできる分):
  1. 期限切れのときは、送信待ち・下書き・編集の途中と、前回いた場所を消さずに「誰のものか」と一緒に残す。同じサーバー・同じ人が入り直したら戻し、違う人なら捨てる。自分で押したログアウトは今までどおり全部消す
  2. ログイン画面に理由を出し、ユーザー名を入れておく。通知を押して来たなら、入り直した後にその発言を開く
  3. (分けてよい) ログインから 12 日ほどで「あと 2 日で切れます」と先に知らせる
- 大きさ (見立て): 中くらい。1 と 2 で 1〜2 PR。3 は別
- 不確かなところ:
  - 401 は、期限切れのほか、別の端末からのセッションの削除・BAN でも返る。パスワードの変更とリセット・ユーザーの削除・通信の回数制限 (ログイン中は既定で 60 秒に 200 回) を超えたときも、サーバーがトークンを消すので次から 401 になる (原文)。回数制限で出された本人の書きかけを残すかは、D-186 で決める。失くした端末のセッションを消した人は、書いたものも消えてほしいはずなので、残すのは期限切れのときだけにしたい。
    HTTP の文言は削除と期限切れで同じ (`Invalid token`)。WebSocket では `token is expired` と `token not valid` に分かれる (`ws.ts` を読んだ)。ログインした時刻を端末で覚えて見分ける手もある
  - 前のアカウントの文を次のアカウントで送らないための今の決まり (#74 など) を崩さないこと。送信待ちには、もう `userId` が付いている
- サーバー側の変更: 上の 1〜3 には要らない。**14 日ごとの入り直しそのものは、サーバーでしか無くせない**。選択肢 (推奨ではない):
  A. 使ったときに DB の期限も延ばす / B. 今のまま (14 日で必ず入り直す) と決める / C. 期限を長くする。友人に伝える Issue は #343

**候補 2: 返信先を、下書きと一緒に残す (不具合)**

- 今の動き (動かした): 発言を長押しして「返信」を選び、「それでお願いします」と打ってから、チャンネル情報を見て戻ると、本文は残るが「alice へ返信」の帯が消えている。そのまま送ると、返信でないふつうの発言になる作り
- 読んだだけ: 返信先は画面の `remember` にだけある (`ChannelScreen` の `replyTo`)。ホームや別のチャンネルへ行って戻る・端末にアプリを終わらされたときも消える見込み
- ほかのアプリ (原文): Signal は引用を下書きの種類の 1 つとして DB に書く (`DraftTable.Draft.QUOTE`)。Element X も下書きに返信先の ID を付ける (`ComposerDraftType.Reply`)。
  Web 版はチャンネルごとの置き場に持つので、ページを開いている間は残る作り。3 つとも残し、このアプリだけが落とす
- 良くなること: 「前に何と言っていたか」を別の所で確かめてから、返信を続けられる。だれへの返事か分からない発言が出ない。返信の通知も相手に届く
- 起きる見込み (見立て): 中くらい。返信を書きながら離れるたびに起きる。帯が消えたことに気づきにくい
- 失うもの: 返信のつながり。送った後に足す方法は無く、消して書き直すことになる
- 直し方のあらまし: `Drafts` にチャンネルごとの返信先 (発言の ID) を足し、本文と一緒に端末へ書く。戻すときは手元の履歴から引き、無ければ 1 件取る (引用の表示と同じ部品)。消されていたら外す
- 大きさ (見立て): 小さい
- 不確かなところ: 本文が空で返信先だけ選んで離れたときも残すか (Element X は、本文が空なら下書きを作らない)。編集 (D-153)・送信待ちから戻す (D-173) と重なったときの優先
- サーバー側の変更: 要らない

**候補 3: 断られた理由を、読める日本語で出す**

- 今の動き:
  - 動かした: ログインでパスワードを間違えると、画面に **`{"message":"Auth info is incorrect"}`** と、応答の中身がそのまま出る
  - 動かした (サーバーの返事だけ。アプリは同じ処理なので、同じように出る見込み): 招待コードが違うと `{"message":"Invite code is invalid"}`、長すぎる名前は 500 で `somethin went wrong :(`
  - 読んだだけ: `userMessage()` は 400・403・500 などで応答の本文をそのまま出す。ログインに限らず、送信・編集・設定・管理の失敗でも同じ。URL を打ち間違えて別のサイトにつながると、そのサイトの HTML が出うる
- 良くなること: 初めて入る人・入り直す人が、何を直せばよいか分かる。最初に触る画面が壊れて見えない
- 起きる見込み (見立て): 中くらい。打ち間違いのたび。候補 1 の入り直しが 14 日ごとにあるなら、そのたびに通る画面
- 失うもの: 無い (打ち直せる)。招待された人があきらめるおそれはある
- 直し方のあらまし: `userMessage()` で JSON の `message` を取り出し、よく当たる文 (ログイン・招待コード・同じ名前など) だけ日本語に替える。知らない文は取り出した英語のまま。HTML や長すぎる本文は「Giracle のサーバーではないようです」などに置き換える
- 大きさ (見立て): 小さい。候補 1 の 2 と同じ画面なので、続けて作ると手戻りが少ない
- 不確かなところ: サーバーの文が変わると英語に戻る (壊れはしない)
- サーバー側の変更: 要らない

**候補 4: 写真の発言は、通知に写真を出す**

- 今の動き: 通知の文は「[画像]」(D-170)。写真そのものを出すのは、D-170 で「認証つきの画像を通知へ渡す作業が増える」として後に回してあった (前の子セッションが確かめたもの。今回は動かしていない)
- ほかのアプリ (原文): Signal (`NotificationBuilder.kt`) と Element X (`NotificationCreator.kt`) は、どちらも会話の形の通知の発言に写真を付ける (`MessagingStyle.Message.setData`)。
  Android の公式の説明「Create a notification」も、画像を含めるときはこれを使うと書く
- 良くなること: 通知だけを数秒見る人が、開かずに中身を見て、返事が要るか決められる
- 起きる見込み (見立て): 写真が送られて、アプリを閉じている人すべて。通知の設定 (既定はメンションと返信だけ) によっては少ない。失うものは無い
- 直し方のあらまし: 写真を小さくして一時の場所に置き、`FileProvider` の URI で渡す。先に今の文だけの通知を出し、取れたら鳴らさずに差し替える (通知を遅らせない)。本文もある発言は、Element X と同じく写真と文の 2 行にする
- 大きさ (見立て): 中くらい
- 不確かなところ:
  - 送られた写真を縮めたものを返す口は、サーバーの添付の取得 (`/message/file/:id`) には見当たらず、元の大きさを取る。通信量の節約 (画像の自動読み込みの設定) に合わせるか、大きさに上限を置く必要がある
  - 一時ファイルを、通知が消えたとき・ログアウトで消すこと。ロック画面に写真が出てよいか (端末の設定に従う見込み)。端末ごとの見え方は、手元では確かめられない
- サーバー側の変更: 要らない

**勧める順 (見立て)**: 1 → 2 → 3 → 4

- 1 は、起きる見込み (サーバーの作りでは全員) と失うもの (書いた文) の両方がいちばん大きく、両側とも動かして確かめてある
- 2 は小さく、起きることを確かめてあり、比べた 3 つが全部できている。1 と触る所 (`Drafts`) が重なるので、並べて子に渡すなら順番か分担を決める
- 3 は 1 の画面の続き。4 は得が人による

**調べて外した案**

- 上へ読み進めている間、今どの日を見ているかを浮かせて出す: Signal (`scrollDateHeader`) と Element X (`FloatingDateBadge`) にある。このアプリは日付の線と、名前の付く行の時刻 (今日でなければ月日も出る) だけで、
  同じ人が 40 件続けた画面では日付が 1 つも見えなかった (動かした)。ふつうは話し手が替わるたびに日付が見えるので、上の 4 つより得が小さいとみた
- ホームの入口 5 行をまとめて、チャンネルを上に寄せる: UI_PRINCIPLES.md 7 章に既に案がある
- 登録したてで参加チャンネルが無い人への案内: 「チャンネル一覧」から参加できると、もう出ている (コードを読んだ)

**確かめていないこと**: 4 つとも、実機とエミュレータでの動き。本番のサーバーの版と、14 日で実際に出されている人がいるか。候補 1 で本物の backend の期限切れをアプリから通したところ (アプリ側は、同じ応答を返す偽のサーバーで見た)。
候補 2 で実際に送った発言の返信先 (帯が消えるところまで)。Discord・Slack が同じ場面でどうしているか (見ていない)

## 2026-12-25

### 手元の確認環境は本番と同じ・離れて戻れば続きから・一度知った名前は正しい・読んだものは読んだまま、を疑う (次の作業の候補探し、子セッション)

入り口: 「手元で動けば、本番でも同じように動く」という当たり前を疑い、確認用のサーバーでだけ切ってある設定を探した。`devtools/start-local-stack.sh` は、backend の見本 (`.env.sample`) と README が
有効を勧める通信の回数制限を切っていた。有効にして、ふつうの操作をしてみるところから始めた。続けて、離れて戻る人・名前を変えた人・電波の悪い所で読む人の順に見た。

このアプリの値は、子セッションが使い捨ての Robolectric のテスト (sdk 35、幅 400dp・高さ 860dp、`Root` ごと。コミットしていない) を動かして出した。
候補 1 は手元で動かした本物の backend `ab702f7` (回数制限あり) につなぎ、候補 2〜4 は偽のサーバーを使った。main は、候補 1 の「今の動き」が `5500fc1` (D-190 入り)、「D-190 より前」と書いた所が `ed3f93f`。
ほかのアプリはソースか公式の説明を読んだだけで、動かしていない。版は Signal Android `c05596c`・Mattermost のスマホ版 `0c1c7f3`・matrix-rust-sdk `cfcc7542`。

**候補 1: 見ているだけで、アプリが自分のログインを切ってしまうのを防ぐ (不具合)**

- サーバーの作り (原文 `Middlewares.ts`):
  - ログイン中は、トークンごとに 60 秒 200 回まで。超えると 429 を返し、**そのトークンを DB から消す**。アイコン・写真の取得も数える
  - 無効なトークンは未ログインと同じ扱いで、IP ごとに 60 秒 25 回まで。それも大きく超えると IP を遮断の表に載せる。遮断を消す処理は `src` に見当たらない (期限が無い)
- 今の動き (動かした。100 人・発言 600 件・話す人 40 人・1 割が写真のチャンネル。画像の控えは空、0.5〜0.7 秒ごとに 1 画面めくる):
  - 上へさかのぼるだけ、または 10 画面さかのぼってメンバー一覧を開くと、**最初の問い合わせから約 15〜17 秒でログインが切れた**。サーバーの記録では、5 回 (さかのぼるだけ 2 回・メンバー一覧も開いた 3 回) とも 201 件まで通り、次から 401
  - 201 件の内訳の例: アイコン 82・写真 47・人の情報 41・履歴 18・その他 13。**アイコンは 1 人につき 2 回**取っている (表示の 1 回と、D-082 の「変わっていないかの確かめ」の 1 回。人の情報も 1 人 1 回)
  - 切れると、書きかけを残したまま「ログインが切れました」のログイン画面へ移り、すぐ入り直せた。IP の遮断は起きなかった (D-186・D-190 が効いている)。ただし入り直した後、控えから前のトークンへ戻る不具合が別に見つかり (D-195)、重なると締め出しまで進んだ例がある (別の子セッションの報告)
  - D-190 より前: メンバー一覧をめくるだけでも約 9 秒で切れた。画面はそのまま画像を取り続け、写真のチャンネルとメンバー一覧を続けて見ると、**アプリの操作だけで IP が遮断され**、入り直しも 429 になった
  - 写真の無いチャンネルを 600 件さかのぼっただけなら、切れなかった (`ed3f93f`)
- 遮断について (curl で確かめた): サーバーを起動し直しても、遮断は残りログインは 429。DB の行を消すと 200 に戻った。
  一度載ると、サーバーの管理者が DB を直すまで入り直せない作り
- 比べた原文: Discord の公式の説明 (Rate Limits) は、`Retry-After` を見て待つこと、上限の値を作り込まないことを求め、無効な要求が続いた IP の制限は一時的。matrix-rust-sdk は 429 の `retry_after` に従ってやり直す。
  Giracle は 429 と同時にトークンを消すので、「断られてから待つ」では間に合わず、手前で抑える必要がある
- 良くなること: 久しぶりに開いてさかのぼる・メンバーを眺めるだけで、ログイン画面に出されない
- 起きる見込み (見立て): 人数で大きく変わる。数十人が話すサーバーで回数制限が有効なら中くらい、数人なら低い。初めて見る顔・写真が多いとき (入れ直した直後・新しい参加者・写真の多いチャンネル) に起きる。控えが残っている 2 回目以降は減る見込みだが、測っていない。
  人が数人なら、アイコンでは届かず、写真の多さだけで決まる
- 失うもの: ログイン (入り直しの手間と、その間の通知)。書きかけは残る。D-190 より前の版では、IP の遮断まで進むおそれがある
- 直し方のあらまし (アプリだけ):
  1. 取ったばかりのアイコンは確かめない (1 人 2 回 → 1 回)。上の例なら 201 回のうち約 40 回が減る。**これだけでは足りない** (約 160 回になるが、そのままさかのぼり続ければ届く)
  2. 直近 60 秒の回数をアプリで数え、上限の手前で画像を待たせる (送信・履歴を先に通す)
  3. 人の情報をまとめて取る。候補 3 と同じ所を触る
- 大きさ (見立て): 1 は小さい。2 は中くらい。PR は分けられる
- 不確かなところ: 上限は環境変数で変わり、アプリからは分からない。数える単位はトークンなので、同じログインを使うほかの通信があれば合わない。待たせると、速くめくったときに画像が遅れて出る。
  `verify-token` が 429 のときにログイン画面へ移るか (D-190 は 401 をきっかけに確かめるので、移らないおそれがある。読んだだけ)
- 確認環境: `start-local-stack.sh` にも、回数制限を有効にして動かす方法があるとよい (今回見つかるまで、手元のテストには出なかった)
- サーバー側の変更: 上の 1〜3 には要らない。選択肢 (推奨ではない): A. 画像を数えない / B. 429 だけ返し、トークンは消さない / C. IP の遮断に期限を付ける / D. 今のまま

**候補 2: さかのぼって読んでいる途中で別のアプリへ行って戻っても、続きから読めるようにする (不具合。いちばん勧める、見立て)**

- 今の動き (動かした。300 件・全部既読。2 回とも同じ): 発言 148〜165 を見ていて、背面に回して前面に戻すと、267〜284 (最新の近く) に飛ぶ。手元の範囲も 241〜299 に差し替わり、「元の位置へ」(D-178) も出ないので、
  上へ読み直して探すことになる。最新の近く (266〜283) を見ていたときは 1 行のずれだけ
- 理由 (原文): つなぎ直すたびに `ChatStore.resync()` が、開いているチャンネルを既読の前後で取り直して差し替える。画面は位置合わせが済んだつもりのままなので、元の発言へ戻さない
- 比べた原文: Mattermost は、つなぎ直したとき前回からの差分だけを取り (`fetchPostsSince`)、手元の一覧に足す
- 良くなること: 昔の話を読みながら、調べ物や返事で別のアプリへ行っても、続きから読める
- 起きる見込み (見立て): 高い。さかのぼって読んでいる途中で、WebSocket がつなぎ直されるたび。背面に回さず、電波が切れて戻ったときも同じ処理を通る (読んだだけ)
- 失うもの: 読んでいた場所
- 直し方のあらまし: 戻ったときに見えていた発言を覚え、その前後を取り直して同じ発言に合わせる (D-178 の戻る処理の部品が使える)。または、離れた所を読んでいる間は範囲を差し替えない
- 大きさ (見立て): 中くらい
- 不確かなところ: 差し替えない案は、離れている間の編集・削除を取りこぼす。既読・新着の件数 (D-162・D-164) との重なり
- サーバー側の変更: 要らない

**候補 3: 人の名前が、古いまま・「不明なユーザー」のまま残るのを直す (不具合)**

- 今の動き (動かした):
  - アプリが休んでいる間に alice が「佐藤」に変えると、つなぎ直しても、起き直しても (2 回とも) alice のまま。人の情報を取るのは最初の 1 回だけで、端末に保存した名前を使い続ける
  - 人の情報の取得が 1 回だけ 502 になると「不明なユーザー」になり、つなぎ直し・起き直しの後もそのまま
- 読んだだけ: つながっている間の変更は WebSocket で届く。人のシートやメンバー一覧を開けば取り直す。`ChatStore.ensureUser()` は、サーバーが返した失敗ならどれでも「消えた人」として入れて保存するので、429・401 でも同じになる見込み
- 比べた原文: Mattermost は、起動のときに前回から変わった人だけをまとめて取り直す (`updateAllUsersSince`)
- 良くなること: だれの発言かが正しく分かる。サーバーの一時的な不調が、名前に残り続けない
- 起きる見込み (見立て): 名前の変更は少ないが、起きると直らずに残る。「不明なユーザー」は、サーバーの入れ替えなどで 502 が出ている間に、初めて見る人がいたとき
- 失うもの: 小さい。ただし取り違えのもとになる
- 直し方のあらまし: 「無い人」とするのは、サーバーが「いない」と答えたときだけにし、ほかの失敗は入れずに後で取り直す。端末から戻した人は、`user/list` でまとめて 1 回取り直す
- 大きさ (見立て): 小さい〜中くらい。2 つの PR に分けられる
- 不確かなところ: 既に「不明なユーザー」で保存された人を、どう直すか。1 人ずつ取り直すと候補 1 の回数が増えるので、まとめて取る
- サーバー側の変更: 要らない

**候補 4: 既読を送れなかったとき、あとで送り直す (不具合)**

- 今の動き (動かした): 既読の送信が 502 の間に最新まで読むと、手元では既読になる。つなぎ直すとサーバーの古い時刻に戻り、**読んだチャンネルにまた未読の印が付く**。送信は 1 回だけで、送り直さない
- 読んだだけ: サーバーの時刻が進まないので、ほかの端末でも未読のまま。自分宛ての既読には送り直しがある (D-167) が、チャンネルの既読には無い。Web 版は手元の時刻を戻さないが、送り直しは無い
- 比べた原文: Signal は、既読をほかの端末へ伝える仕事を、つながるまで待って 1 日の間やり直す (`MultiDeviceReadUpdateJob`)
- 良くなること: 読んだものは読んだまま。未読の印を信じられる
- 起きる見込み (見立て): 低〜中。電車・地下など、読んだ瞬間に電波が切れたとき。次にそのチャンネルを開けば直る
- 失うもの: 小さい (もう一度開く手間)
- 直し方のあらまし: 送れていない時刻をチャンネルごとに覚え、つながったら送る。サーバーの古い値で手元を戻さない (D-167 と同じ考え)
- 大きさ (見立て): 小さい
- 不確かなところ: アプリを終わらせた後も覚えておくか。「未読にする」のように、わざと時刻を戻す操作があれば、それと競わないこと
- サーバー側の変更: 要らない

**勧める順 (見立て)**: 2 → 1 → 3 → 4

- 2 は、人数やサーバーの設定に関わらず、ふだんの行き来で起きる
- 1 は失うもの (ログイン) がいちばん大きいが、D-190 で書きかけは残るようになった。起こしたのは 100 人・話す人 40 人・控えなし・速いめくりの条件で、人数が少なければ起きにくい。
  本番で回数制限が有効で、人数も多いと分かれば 1 が先
- 3 の「まとめて取る」は 1 の回数も減らすので、1 の後に続けると手戻りが少ない

**調べて外した案**

- つなぎ直したときに、ミュート・通知の設定・ロール・カスタム絵文字も取り直す: 取り直していないことは原文で見たが、変わることが少なく、得が小さいとみた
- アーカイブ済みのチャンネルで入力欄を閉じる: アプリの入力欄に見分けが見当たらなかった (grep だけ)。サーバーが送信を断るかは見ていない

**確かめていないこと**: 4 つとも、実機とエミュレータでの動き。候補 1 は、本番で回数制限が有効か・上限の値・人数・前段 (Cloudflare) を通した IP の渡り方と、控えがある 2 回目以降の回数。
候補 1 で切れる速さは、テストが一定の間でめくった値で、人の読み方ではない。候補 2 で、背面に回さず電波だけが切れたとき

## 2026-12-25 (2 回目)

### 送ったもの・届いたものは、普通の形のまま変わらない、を疑う (次の作業の候補探し、子セッション)

入り口: 写真は普通の縦横比・一度出した文はずっと正しい・端末の時計は合っている、という当たり前を疑い、写真を縮める所・消した発言が残る所・時刻を比べる所を読んだ。
確かめたことは、b32be3d に使い捨てのテスト (Robolectric、sdk 35) を足して自分で動かした値。テストは `claude/research-1225-repro` の `devtools/repro-1225b/` にある (main には入れない)。
比べたアプリは原文を読んだだけ: Signal Android `c05596c`・Element X Android `b77ba32`・Telegram Android `4a0740d`・Web 版 `0653ef7`。

**候補 1: PNG が、設定に反して縮まらない (D-025 の実装の誤り)**
- 今の動き (動かした): 透過の無い 3000×2000 の PNG (乱数の模様、18.0 MB) は縮まらず、元のまま送る扱いになる。同じ絵を JPEG の決まりで縮めると 2048×1365・1.7 MB。
  1080×2400・1080×5000・1080×12000 の文字の PNG も縮まらない
- 原因 (読んだ): `ImageShrinker.shrink` は、2048px に縮めて読み込んだ**後**の大きさで「長辺が 2048px 以下の PNG はそのまま」を判定する。必ず当てはまるので、PNG は縮まない。
  D-025 と設定の画面は「長辺 2048px の JPEG にして送る」。`ImageShrinkerTest` には、大きい PNG が縮むことを見るテストが無い
- 良くなること: 大きい PNG の送信の待ち時間と通信量が減る。元が上限を超えていて縮めれば入る PNG も送れる (選んだ時点では断らず、縮めた後の大きさで見る作りなので、今はアップロードの段で断られる。読んだだけ)
- 起きる見込み (見立て): スクリーンショットが PNG の端末では、ふだんから元のまま送っている。文字の画面なら 0.4 MB ほど (1080×2400) で、縮める得は小さい。困るのは写真の多い画面や大きい絵
- 失うもの: 通信量と時間。中身は失わない
- 直し方: 元の大きさで判定する。**単独で直すと、今は無事な縦長の PNG が候補 2 の読めない画像になる**ので、候補 2 と同じ PR か、後にする。大きさ: 小
- サーバー側の変更: 不要

**候補 2: 縦に長いスクリーンショット (JPEG) が、送ると読めなくなる**
- 今の動き (動かした。文字の大きさ 42px の画面の絵): 長辺だけを 2048px に合わせるので、幅が縮む

  | 元 (JPEG) | 送るもの | 画面の幅 (800px) に広げて見た感じ |
  |---|---|---|
  | 1080×2400 | 922×2048 | 読める |
  | 1080×5000 | 442×2048 | 少しぼけるが読める |
  | 1080×12000 | 184×2048 | 字がつぶれ、数字を読み違える (`48213` の 1 が欠ける) |

- 送った側には知らせが無い。受け取った側からは元に戻せない (送り直してもらうしかない)
- 受け取る側にも同じ形の弱さがある: 大きく開く画面も長辺で縮めて読む。同じ頼み方で 1080×12000 は幅 310px になった (3440px で頼んだとき。42px の字はぼけるが読める。小さい字は確かめていない)
- 比べた原文: Element X は縦と横の**両方**が 1280 を下回らない範囲でだけ縮める (`calculateInSampleSize`) ので、幅 1080 の縦長は縮まない。大きく開く画面は、Signal が場所ごとに読む部品 (`SubsamplingScaleImageView`) を使う。
  送る側の Signal (長辺 1600〜4096) と Telegram (長辺 1280・2560) は長辺で縮めていて、手本にならない
- 起きる見込み (見立て): 縦長を JPEG で送ったときだけ。Galaxy は既定が JPG と書く記事が 2 つある (Android Police 2020 年・TechBone の One UI 3 向け。Samsung の公式ページは JPG と PNG から選べるとだけ書く)。
  縦長の撮り方でも JPG になるかは、どのページにも書かれておらず、未確認。長いやり取りや記事を撮って送る人なら月に何度か
- 失うもの: 送った画像の中身 (設定を切って送り直せば届く)
- 直し方: 短辺にも下限を置き (例: 短辺が 1080px を下回るまでは縮めない)、上限は画素数で見る。候補 1 と同じ関数。大きさ: 小。受け取る側を場所ごとに読むのは中で、別の作業
- 不確かなところ: 長い画像を縮めずに JPEG にするときのメモリ (1080×12000 で約 52 MB。計算した値)
- サーバー側の変更: 不要

**候補 3: 消した発言・直した発言の文が、通知と引用に残る**
- 今の動き (動かした):
  - 通知: 出した後に、その発言の編集・削除の知らせを受けても、通知の文は元のまま。次の発言が届くと、消した発言と並べてもう一度出る
  - 引用: 画面を開いたまま引用元を編集・削除しても、引用は元の文のまま。開き直すと、近くの発言 (履歴にあったもの) への引用は消えるが、遠くの発言 (取り寄せたもの) への引用は、開き直しても消した文が残る
    (`MessageCache` はアプリが動いている間残る。200 件まで)
- 引用は 2026-12-23 の調べで「見込みが低く失うものも小さい」として外した。今回は通知にも残ることと、開き直しても残ることが分かったので、合わせて挙げ直す
- 比べた原文: Signal は削除を受けると通知を作り直す (`handleRemoteDelete` → `updateNotification`)。Telegram も通知から消す (`removeDeletedMessagesFromNotifications`)。Web 版は、編集・削除の知らせを受けると引用の控えも書き換える (`UpdateMessage.ts`・`MessageDelete.ts`)。引用は Web 版より劣っている
- 起きる見込み (見立て): 間違えて送って消すのは時々。消した側は消えたと思っている
- 失うもの: 消した人の期待 (見せたくない文が残る)。本文は失わない
- 直し方: 削除・編集の知らせで、`Notifier` の覚えている行を外す・書き換えて鳴らさずに出し直す (行が無くなれば通知も消す)。引用は履歴と削除の知らせを見て変える。大きさ: 小〜中
- 不確かなところ: アプリの接続が切れていてプッシュだけで届いた通知には、削除の知らせが来ない (backend `ab702f7` の削除の処理にプッシュを送る所は無い。読んだだけ)。そこまで直すにはサーバー側の変更が要る

**候補 4: 端末の時計がずれていると、送り直しの「もう届いている」の判定を誤る**
- 今の動き (動かした。`Outbox` だけに偽の履歴を渡した):
  - 時計が 10 分遅れ、5 分前に同じ本文 (「了解」) を送っていると、新しい「了解」は送られずに送信待ちから消える
  - 時計が 10 分進み、本当は届いていると、もう一度送る (二重)
  - ずれが無ければ、どちらも正しい
- 原因 (読んだ): 端末の時刻 (書いた時刻) とサーバーの時刻を、2 分の幅だけで比べる (`findDelivered`)
- 起きる見込み (見立て): とても低い。時計を手で変えていて、圏外で送り、同じ本文が最近にあるときだけ。アプリが動いている間に自分が送り終えたものは除かれる (#327) ので、消えるほうは、別の端末で送ったか、アプリが終了した後に限られる
- 失うもの: 短い発言 1 つ、または二重の送信
- 直し方: 応答の `Date` ヘッダーで、ずれを覚えて足し引きする。大きさ: 小。根本は送信の重複を防ぐ ID (S-8、サーバー側)

**勧める順 (見立て)**: 2 と 1 を 1 つの PR (同じ関数で、1 だけ直すと 2 が広がる) → 3 → 4 (S-8 を待ってよい)。急いで単独で出すほどのものは無い。

**調べて外した案**
- 編集で足したメンションが相手に知らされない: 通知を作るのは送信のときだけ (backend を読んだだけ)。サーバー側の話で、アプリでは直せない
- 端末を替えたとき: バックアップは切ってあり (`allowBackup="false"`)、入り直すだけ。残っていた下書きと送信待ちは移らないが、替える瞬間に限られる
- 開いている Issue: 今回の結果で価値が変わったものは無い

**確かめていないこと**: 4 つとも、実機とエミュレータでの動き。縮める処理は `BitmapFactory` の経路で確かめた (実機の Android 9 以降は `ImageDecoder`。同じ倍率の計算を使うのは読んだだけ)。
実際の端末で撮った縦長のスクリーンショット。本番で縦長の画像や発言の削除がどれくらいあるか。リンクの埋め込みは引用と同じ関数を使うが、動かしていない

## 2026-12-26

### 語を並べれば見つかる・通知は鳴るか鳴らないかの 2 つでよい・読み終えたらホームへ戻る・写真は流れていくもの、を疑う (次の作業の候補探し、子セッション)

入り口: 最近の 4 回は「失う・消える・残る」の不具合に寄っていたので、「人がこのアプリを開く前と、読み終えた後に何をするか」から入った。
Web 検索・RSS リーダー・写真のアルバムなど、チャットではない道具で当たり前にできること (語を並べる・次の未読へ進む・写真だけを眺める) が、ここでもできるかを順に試した。
途中で、**検索の「添付あり」「URL あり」がサーバーの不具合で必ず失敗している**のを見つけた。

このアプリの値は、子セッションが main `741467a` に使い捨てのテスト (Robolectric、sdk 35、幅 400dp・高さ 860dp、`Root` ごと。コミットしていない) を足し、
手元で動かした本物の backend `1bf0ee6` (2026-12-26 の最新) につないで出した。サーバーだけの値は HTTP で問い合わせて出した。
ほかのアプリはソースか公式の説明 (Slack は補助のエージェントが開いて引用した) を読んだだけで、動かしていない。版は Signal Android `c05596c`・Element X Android `1ebe724`・Mattermost のスマホ版 `0c1c7f3`・Telegram Android `4a0740d`。

**候補 1: 検索で、語を並べても、「添付あり」「URL あり」を選んでも見つかるようにする (不具合を含む。いちばん勧める、見立て)**

- 今の動き (動かした)。「来週の土曜に箱根へ旅行に行く予定です。宿は駅前」という発言に対して:

  | 打った語 | 結果 |
  |---|---|
  | `箱根` | 見つかる |
  | `箱根 宿`・`箱根　宿` (全角の空白)・`宿 箱根` | 見つかりませんでした |
  | `箱根　` (後ろに空白が残っただけ) | 見つかりませんでした |

- 「添付あり」「URL あり」(動かした): 選ぶと必ず「サーバーが処理できませんでした (500)。入力が長すぎる、同じ名前が既にある、…」と出て、**選ぶ前の結果がそのまま下に残る**。添付の無い発言も並ぶので、絞り込めたように見えて違う
  - サーバーの記録は `SQLiteError: no such column: Message.id`。あり・なし・添付・URL の 4 通りとも 500。1 つ前に調べた版 `ab702f7` でも同じ
  - 同じ形の書き方 (`messages.findMany` の条件の中の `exists`) は 2026-07-07 の `3537d55` からある (読んだだけ。その版は動かしていない)。Web 版も同じ窓口を使うので、同じく失敗する見込み
  - `docs/FEATURES.md` の「URL/添付の有無」の確認は L (`LiveServerTest`) になっているが、このテストはこの条件を渡していない (原文)
- 理由 (原文): サーバーは、送られた文字列をまるごと 1 つの語として `LIKE '%…%'` で探す。アプリは打ったものを空白も含めてそのまま送る
- ほかのアプリ (原文): Signal は空白で分けて、全部の語を含むものを探す (`SearchTable.createFullTextSearchQuery`)。
  Slack の公式の説明「Search in Slack」は、続いた句を探すときは引用符で囲む、と書く (並べた語がどう扱われるかは、はっきりとは書いていない)
- 良くなること: 昔の約束・住所・リンク・ファイルを、うろ覚えの語 2 つで見つけられる。今は「無い」と言われて、あるのに諦める
- 起きる見込み (見立て): 高い。検索する人が 2 語を並べるのはふつうの使い方。「添付あり」は、押せば必ず起きる。検索を使う回数そのものは分からない
- 失うもの: 発言は失わない。「無い」という間違った答えを信じる
- 直し方のあらまし (アプリだけ。3 つに分けられる):
  1. 前後の空白を落として送る (1 行)
  2. 語が 2 つ以上なら、いちばん長い語でサーバーに聞き、残りの語はアプリで絞る。印 (D-184) も語ごとに付ける
  3. 添付・URL の条件はサーバーに送らず、アプリで絞る (検索の応答には、添付とプレビューの情報が入っている)。失敗したときは、前の結果を消す
- 大きさ (見立て): 1 はとても小さい。2 と 3 は同じ仕組み (ページを続けて取り、合うものだけ残す) なので、合わせて小〜中
- 不確かなところ: アプリで絞ると、合うものが少ないとき何ページも取る。1 ページ 30 件なので、1 回に取るページ数に上限を置き、続きは「さらに読み込む」に任せる (D-194 の回数にも数える)。
  空白を含む句をそのまま探したい人には、引用符で囲む形が要るかもしれない
- サーバー側の変更: 無くても作れる。ただし、サーバーが直れば 3 は要らなくなり、速い。選択肢は `docs/SERVER_CHANGES.md` の S-15

**候補 2: チャンネルごとに「自分宛てだけ」通知を選べるようにする**

- 今の動き (動かした。プッシュは、backend が受信口へ送った回数。1 = 届いた、0 = 届かない):

  | 設定 | 友人の部屋: ふつう / 自分宛て | にぎやかな部屋: ふつう / 自分宛て |
  |---|---|---|
  | メンション・返信のみ (既定) | 0 / 1 | 0 / 1 |
  | すべて | 1 / 1 | 1 / 1 |
  | すべて + にぎやかな部屋をミュート | 1 / 1 | 0 / **0** |

  - 「友人の部屋は全部、にぎやかな部屋は自分宛てだけ」は、どの組み合わせでも作れない。ミュートすると、名指しで呼ばれても鳴らない (受信箱には入る)。アプリが動いている間の知らせも同じだった
- 読んだだけ: 通知は Android のチャンネル 1 つ (「メッセージ」) に出る。OS の会話ごとの設定で静かにしても、同じ会話の自分宛てを分ける手がかりは無い
- ほかのアプリ (原文):
  - Element X は部屋ごとに「All messages」「Mentions and replies only」「Mute」
  - Mattermost はチャンネルごとに「All new messages」「Mentions only」「Nothing」
  - Signal は、ミュート中でもメンション・返信を鳴らすかを会話ごとに選べる (`NotificationStateProvider.breaksThroughMute`)
  - Slack は「メンションと DM だけ」のまま、決めたチャンネルだけ全部知らせる例外を作れる (公式の説明「Configure your Slack notifications」)
- 良くなること: 大事な部屋の話に気づけて、呼ばれたことも逃さず、うるさくない。今は「うるさい」「気づかない」のどちらかを我慢する
- 起きる見込み (見立て): にぎやかさの違うチャンネルに 2 つ以上いる人すべて。既定 (メンションのみ) のままで足りる人には変わらない。通知はアプリを開くきっかけなので、効くときの差は大きい
- 失うもの: ミュートした部屋で呼ばれたことに気づくのが遅れる
- 直し方のあらまし: チャンネル情報の「通知をミュート」を「すべて・自分宛てだけ・ミュート」の 3 つにする。「自分宛てだけ」は端末に覚え、ふつうの発言のプッシュと知らせを、出す前に捨てる (プッシュの中身に種類 `type` が入っている)
- 大きさ (見立て): 小〜中
- 不確かなところ:
  - サーバーの設定が「すべて」でないと、友人の部屋の全部は届かない。3 つのどれを選んでも期待どおりになるように、設定の見せ方を決める必要がある。サーバーの設定は全端末に効くので、Web 版の通知も増える
  - 捨てる通知でも端末は起きる (電池)。端末ごとの設定になり、ほかの端末と揃わない
  - 時間を決めたミュート (Signal は 1 時間〜1 週間) も同じ画面の話だが、分けて後にする
- サーバー側の変更: 端末ごとでよければ要らない。全端末で揃えるなら、チャンネルごとの通知の範囲をサーバーに持つ必要がある

**候補 3: 読み終えたら、ホームに戻らずに次の未読へ進めるようにする**

- 今の動き (動かした。24 チャンネル、未読は 3・10・16・22 番目):
  - ホームの 1 画面に見えるチャンネルは 8 個。並びは利用者が決めた順のままなので、**未読 4 つのうち見えるのは 1 つ**で、下にあと 3 つあることはどこにも出ない
  - 1 つ読み終えた画面にも、ほかに未読が 3 つあることの手がかりは無い。戻ると、同じ 8 個が見える
  - 次を読むには、戻る → (スクロールして探す) → 押す。未読が見えていても 1 つにつき 2 回、見えていなければ 3 回以上
- ほかのアプリ (原文):
  - Telegram は、一番下でさらに引き上げると次の未読へ移る (「Pull up to go to the next unread channel」)。ただし放送型のチャンネルと、グループの話題だけで、ふつうのグループには無い (`getNextUnreadDialog`)
  - Slack のスマホ版は「Catch up」で、未読の会話を横へ払って順に片付ける (公式の説明「View all your unread messages」)
  - Mattermost のホームには未読だけの絞り込みがある。UI_PRINCIPLES.md 7 章の「未読のチップ」(まだ作っていない) も同じ考え
- 良くなること: 朝や休み時間に、たまった未読を続けて読める。下の方の未読に気づく
- 起きる見込み (見立て): 参加チャンネルが 1 画面に収まらない人なら、開くたび。数個しか無い人には差が小さい。失うものは手間と見落とし
- 直し方のあらまし: 最新まで読み終えて、ほかに未読 (ミュートを除く) があるときだけ、入力欄の上に「次の未読: #名前 (あと 3)」を出す。ホームの並びの順で次を選び、履歴に積まずに入れ替える (戻るとホーム)
- 大きさ (見立て): 小〜中。未読の一覧 (`hasNew`)・並び (`channelOrder`) は手元にある
- 不確かなところ: 読み終えたすぐ後に出ると、書こうとした指が当たるおそれがある。引き上げる動きは一覧のスクロールと取り合うので勧めない。右下のボタン (D-164・D-182) と場所を分ける。
  7 章の「未読のチップ」とどちらを先にするか。見落としを減らすのはチップ、続けて読むのはこちら
- サーバー側の変更: 要らない

**候補 4: チャンネルの写真とファイルを、まとめて見返せるようにする**

- 今の動き (動かした): 前に送られた写真を探す道は 2 つだけ。上へさかのぼるか、検索の結果を見るか。検索の結果に写真は出ず、写真だけの発言は名前と「添付 1 件」だけなので、12 枚あっても見分けが付かない。
  「添付あり」は候補 1 のとおり失敗する。チャンネル情報にも入口は無い
- ほかのアプリ (原文): Signal (`MediaOverviewActivity`)・Telegram (「Shared Media」)・Element X (「Media and files」)・Mattermost (`channel_files.tsx`) の 4 つとも、会話ごとの一覧を持つ。Web 版には見当たらない (検索の画面を grep した範囲)
- 良くなること: 旅行の写真・前にもらった資料に、いつ送られたか覚えていなくても戻れる。会話が流れても残る場所になる
- 起きる見込み (見立て): 写真をよく送る集まりなら月に何度か。失うものは無い (さかのぼれば見つかる)
- 直し方のあらまし: チャンネル情報に「写真とファイル」を足し、写真は格子、ファイルは行で並べ、押すと開く・その発言へ跳ぶ。先に、検索の結果の行に小さい写真とファイル名を出すだけでも効く (小さい)
- 大きさ (見立て): 中。検索の行だけなら小
- 不確かなところ: **サーバーの「添付あり」が直っていないと、全部の発言をめくって探すことになる** (30 件で 1 回)。
  縮めた画像を返す口が無い (2026-12-24 に確かめたもの) ので、格子でも元の大きさを取る。通信量と回数制限 (D-194) の両方に効く
- サーバー側の変更: S-15 が直ってから作るのがよい

**勧める順 (見立て)**: 1 → 2 → 3 → 4

- 1 は、押せば必ず失敗するものと、ふつうに使えば「無い」と間違って答えるものの直しで、起きることを両側とも動かして確かめてある。空白を落とす 1 行だけでも先に出せる
- 2 は効く人が限られるが、代わりの手が無く、比べた 4 つともできている
- 3 は毎日効きうるが、参加チャンネルの数による。4 はサーバーの直しを待つのがよい

**調べて外した案**

- 自分の発言に付いたリアクションを知らせる: 後で付いても、その発言まで戻らないと気づけない (受信箱にもプッシュにも入らない。backend を読んだだけ)。Signal は通知する。
  つながっている間の分だけアプリで知らせると、閉じている間の分が抜けて信じられないので、サーバー側の話とした
- 「未読にする」: S-11 のとおりサーバー側で断られる。新しい理由は見つからなかった

**上流の更新** (子セッションが差分を読んだ): backend `ab702f7` → `1bf0ee6` は、応答の型の定義と、消えたメッセージへの URL プレビューの挿入の防止。Web 版 `0653ef7` → `ae2d592` は、手元用の偽サーバーと、`role::Deleted` の中身を文字列の ID として読む直し。
どちらもアプリに足す機能は無い。新しい 2 つにつないで `LiveServerTest` 10 件が通り、`role::Deleted` はアプリが前から両方の形で読む (原文)

**確かめていないこと**: 4 つとも、実機とエミュレータでの動き。本番のサーバーで「添付あり」が失敗するか (外からの問い合わせは 403 で断られ、ログインも要る)。Web 版の画面での失敗。
候補 2 で、捨てる作りにしたときの OS の扱い (プッシュを受けて通知を出さないことが続くと、届き方が変わるか)。本番の参加チャンネルの数・通知の設定・検索の使われ方
