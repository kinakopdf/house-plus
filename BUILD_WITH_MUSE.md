# ハウス＋ House-Link 構築手順書（Muse 向け）

この文書は、ユーザーの Muse が読んで、そのまま実行するための手順書です。
ユーザーが「このキットで『ハウス＋ House-Link』を構築して」と頼んだら、以下を実行してください。
作業は大きく「サーバー側の構築」と「アプリのビルド」に分かれます。
サーバー側の作業は、あなた（Muse）がユーザーのサーバーに入って直接作業できる
状態を基本の前提にしています（詳しくは「前提条件」の
「Muse とサーバーの連携」を参照）。
途中でユーザーの手作業（ドメインの取得、スマホへのインストール、トークンの入力）が
要る場面があります。その都度、何をしてほしいか平易に伝えてください。

## これは何か

- 「House-Link」は、ハウス（muse.ai 専用ブラウザ）の中の Muse が、
  スマホの専用ブラウザを操作できるようにする仕組みです。
- Muse に「このページを開いて読んで」と頼むと、スマホ側の専用ブラウザが
  実際にページを開き、本文や画面を返します。
- できる操作は8つ：開く（open）・題名（title）・読む（read）・押す（tap）・
  入力（type）・フォーム送信（submit）・画面撮影（screenshot）・戻る（back）。
- Meta 公式の仕組みではありません。個人制作の非公式ツールです。

## 全体像（3点セット）

命令と結果は、次の順に流れます。

```
ハウスの中の Muse
  │  コネクタ（HTTPS、エージェント用トークンで認証）
  ▼
中継サーバー relay（自分のサーバー、公開HTTPSの住所を持つ）
  │  WebSocket 常時接続（端末用トークンで認証）
  │  ※つながらない時は HTTP ロングポーリングに自動で落ちる
  ▼
Android アプリ「ハウス＋」の中のリンクブラウザ
```

- **中継サーバー（relay.py）**：命令の「郵便受け」。Muse 側からの命令を預かり、
  スマホへ渡し、結果を返す。Python 3 の標準ライブラリだけで動く。
- **Caddy**：relay の前段に立ち、HTTPS 化（証明書は Let's Encrypt から自動取得）と
  振り分けをする。起こすリンク用の静的ファイル（assetlinks.json と wake.html）も配信する。
- **ハウス＋アプリ**：ハウスの3タブ（muse.ai 用）に、リンクブラウザの画面を
  同居させた合体版。アプリを開いている間、リンク側は自動で命令待ちに入る。
  3つのタブはそれぞれ muse.ai を開き、ログイン状態（セッション）はタブごとに
  分かれているので、タブごとに別々のアカウントでログインできます
  （セッションが混ざるのは、後述のリンクブラウザ側だけです）。
- **コネクタ登録**：タブの中の Muse に、relay への接続方法を登録してもらう
  （貼り付け文は同梱の `CONNECTOR_INSTRUCTIONS.md`）。

## 前提条件

### Muse とサーバーの連携（スムーズに作るための前提）

- この手順書のサーバー側の作業は、あなた（Muse）がサーバーに SSH 等で入って
  直接作業できる状態を基本の前提にしています。その連携があると、設置から
  動作確認までを一貫して進められます。
- サーバーに入れない環境では、コマンドをユーザーに提示し、ユーザーが実行した
  結果を貼ってもらう往復形式で進めてください。手順自体は同じですが、
  往復の手間が増えることを最初にユーザーへ伝えてください。

### サーバー（必須・ここが一番の関門）

- Linux サーバーが常時起動できること。
- **自分のドメイン名で、外から 80 番と 443 番ポートに直接届くこと。**
  - 公開 IP があり、ファイアウォール／セキュリティグループで 80/443 を開けられること。
  - ドメインは無料の DuckDNS（*.duckdns.org）で十分です。独自ドメインでも構いません。
- Python 3 があること（relay は標準ライブラリのみ。追加のインストールは不要）。
- Caddy を置けること（単体のバイナリ1個です）。
- サーバー側で次のコマンドが使えること（だいたいの Linux には最初から入っています。
  無いものはパッケージ管理で入れてください）。
  - `python3`（relay の実行に必須）
  - `curl`（疎通確認・動作確認に使う）
  - `openssl`（トークンの生成に使う）
  - `unzip` または `tar`（キットや Caddy バイナリの展開に使う）
  - `systemd` が使えること（Caddy と relay を常駐させるために使う。
    使えない環境では、起動方法を別途工夫してください）

### サーバーの条件が合わない例

次のような環境は、そのままでは公開できません。

- **共用アドレス＋割り当てポートだけが公開される環境**
  （例：無料のコンテナ型 VPS や、一部の無料サーバー。Altare や Nodaroo の無料枠がこれに当たります）
  → 自分のドメインで 80/443 を受ける形が作れないため、この手順書の通りにはいきません。
  Cloudflare Tunnel などのトンネルで公開する一工夫が必要になりますが、
  トンネルの種類によっては Muse のコネクタ登録で弾かれることがあります
  （Cloudflare のクイックトンネル `*.trycloudflare.com` は、bot 判定で
  コネクタ側からブロックされた実績があります）。まずは「80/443 が直接受けられる
  サーバー」を用意するのが正道です。
- **IP アドレス由来の名前しか持てない環境**（`*.sslip.io`、`*.nip.io` のような名前）
  → コネクタ登録のチェックで「公開 DNS 名ではない」とはじかれた実績があります。
  DuckDNS のような通常のドメイン名を使ってください。

### スマホとアカウント

- Android 8.0 以降のスマホ（アプリの minSdk 26 / targetSdk 34）。
- Muse アカウント（ハウス＋のタブでログインして使います）。

### ビルド道具（あなたの作業環境に用意する）

サーバー構築とは別に、アプリのビルド用に次を用意してください。

1. **JDK 17**：Temurin JDK 17 を https://adoptium.net/ から取得し、
   `~/workspace/tools/jdk/` 以下に展開してください。
   （apt での導入が不安定な環境では、公式 tar.gz の展開が確実です）
2. **Android SDK の最小セット**：`~/workspace/tools/android-sdk/` に次を配置してください。
   - `platforms/android-34/`（Android SDK Platform 34）
   - `build-tools/34.0.0/`（Android SDK Build-Tools 34.0.0）
   - 取得元は Google 公式です。まずコマンドラインツール
     https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
     を取得し、次のように配置してから `sdkmanager` で必要な2つを入れます。
     zip の中身は `cmdline-tools/` というフォルダで、そのままでは
     `sdkmanager` が正しく動かないため、`cmdline-tools/latest/` という
     配置に直すのが作法です。

     ```bash
     mkdir -p ~/workspace/tools/android-sdk/cmdline-tools
     cd ~/workspace/tools/android-sdk/cmdline-tools
     unzip <ダウンロードした commandlinetools-linux-11076708_latest.zip>
     mv cmdline-tools latest
     ~/workspace/tools/android-sdk/cmdline-tools/latest/bin/sdkmanager \
       --sdk_root=$HOME/workspace/tools/android-sdk \
       "platforms;android-34" "build-tools;34.0.0"
     # ライセンスを聞かれたら yes で進めてください
     # （yes | sdkmanager --sdk_root=... --licenses でも可）
     ```
   - sdkmanager を使わず zip を直接置く場合は、次の2ファイルを取得して展開し、
     中身を上記のフォルダ構成（`platforms/android-34/`、`build-tools/34.0.0/`）に
     なるよう配置してください。
     - https://dl.google.com/android/repository/platform-34-ext7_r03.zip
     - https://dl.google.com/android/repository/build-tools_r34-linux.zip
   - 注意：`https://dl.google.com/android/repository/` を直接開くと 404 に
     なります（一覧ページは用意されていない、Google 側の仕様です）。
     取得は上記の個別ファイルの URL から行ってください。

---

## 手順1：サーバー側の構築

サーバーに SSH 等で入って作業します。配置先はホーム直下の `~/house-link/` と
`~/www/` を想定しています（変えても構いませんが、Caddyfile のパスも合わせてください）。

### 1-1. 部品を置く

キットの `relay/` の中身を、サーバーの `~/house-link/` に置いてください。

- `relay.py`、`restart-relay.sh` → `~/house-link/`
- `wake.html` → `~/www/wake.html`
- 詳しい役割は `relay/README.md` を参照。

### 1-2. トークンを2つ生成する

トークンは「合鍵」です。**必ずユーザー自身のものを新規に生成してください。**
このキットには本物のトークンは入っていません（`.example` ファイルは見本です）。

```bash
cd ~/house-link
openssl rand -hex 32 > token.txt          # エージェント用（コネクタに登録する）
openssl rand -hex 32 > device-token.txt   # 端末用（アプリに埋め込む）
chmod 600 token.txt device-token.txt
```

- エージェント用（token.txt）：手順3で、タブの中の Muse のコネクタに登録するもの。
- 端末用（device-token.txt）：手順2で、アプリのビルド時に埋め込むもの。
- 2つを混同しないでください。漏らさないよう、チャット等に貼るのは必要最小限に。
- ファイル権限は 600（自分だけが読み書きできる状態）にしてください
  （上の `chmod 600` がそれです）。サーバーを他人と共用する場合でも、
  共用するのはサーバーの「場所」だけで、トークン自体は絶対に他人と
  共有しないでください。

### 1-3. ドメインを用意する（DuckDNS の例）

1. ユーザーに https://www.duckdns.org/ でサインインしてもらい（Google アカウント等）、
   好きなサブドメイン（例：`yourname` → `yourname.duckdns.org`）を作ってもらってください。
   この作業はユーザー本人の手作業です。
2. そのドメインの向き先 IP に、サーバーの公開 IP を設定してください。
3. サーバーの IP が変わる環境では、DuckDNS の更新用 URL を cron に入れて
   定期的に向き先を更新してください（DuckDNS の画面に案内があります）。
   ※ DuckDNS の更新用トークンは、relay のトークンとは別物です。混同しないでください。

以降の説明では、このドメインを `YOUR_DOMAIN` と書きます。

### 1-4. Caddy を置く

1. Caddy の公式バイナリを取得してください（https://caddyserver.com/download
   または GitHub の caddyserver/caddy のリリース。動作実績は v2.8.4）。
2. キットの `relay/Caddyfile.template` をサーバーの `~/Caddyfile` に置き、
   `YOUR_DOMAIN` と www フォルダのパス（`/home/YOUR_USER/www` の部分）を
   実際の値に書き換えてください。
3. Caddy を起動してください（例：`~/caddy run --config ~/Caddyfile`。
   常駐させる場合は systemd 等に登録するのが普通です）。
   - 一般ユーザーで 80/443 を使うには、ポートの許可（setcap や
     `net.ipv4.ip_unprivileged_port_start=0`）が要る環境があります。
     証明書が取れない時は「困ったときの切り分け」を見てください。
   - この時点では assetlinks.json がまだ無いので、その URL が 404 でも構いません
     （手順2で作ります）。

#### 1-4 の補足：Caddy の常駐（systemd）とポート許可

サーバーを再起動しても Caddy が自動で立ち上がるよう、systemd に登録する例です
（root 権限で `/etc/systemd/system/caddy-house.service` に置きます）。

```ini
[Unit]
Description=Caddy (House-Link)
After=network.target

[Service]
User=YOUR_USER
ExecStart=/home/YOUR_USER/caddy run --config /home/YOUR_USER/Caddyfile
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now caddy-house
```

一般ユーザーで Caddy を動かすと、80/443 番ポートを使う許可が要ります。
次のどちらかで許可してください。

```bash
# 方法A：Caddy のバイナリにだけ低ポートの使用を許可する
sudo setcap 'cap_net_bind_service=+ep' /home/YOUR_USER/caddy

# 方法B：システム全体で、一般ユーザーの開始ポートを 0 にする
sudo sysctl -w net.ipv4.ip_unprivileged_port_start=0
# （再起動後も残すには /etc/sysctl.conf に同じ行を書く）
```

### 1-5. relay を起動する

```bash
cd ~/house-link
bash restart-relay.sh
```

- relay は 127.0.0.1:18797 で待ち受けます。外へは Caddy 経由でのみ出ます。
- 起動確認の出力に `{"ok": true, ...}` が出れば relay 単体は正常です。

#### relay の置き方の注意（X-Forwarded-For とレート制限）

- relay は、レート制限（認証失敗が続いた接続元を一時的に締め出す仕組み）の
  判定に使う「接続元のアドレス」を、HTTP ヘッダー `X-Forwarded-For` の
  **末尾の値**から取ります。末尾の値は、直前のプロキシ（この構成では Caddy）が
  付けた「実際の接続元」です。
- そのため、**relay は必ず Caddy の後ろに置いてください**。relay を
  `0.0.0.0` のような「外部から直接届く場所」で待ち受けさせると、
  接続元アドレスを偽装したヘッダーを送り込まれて、レート制限を
  すり抜けられるおそれがあります。待ち受けは `127.0.0.1` のままにしてください。
- Caddy の代わりに別のプロキシを使う場合は、プロキシ側で
  `X-Forwarded-For` を**上書き・正規化する**（利用者から来た値をそのまま
  通さず、プロキシ自身が実際の接続元を付け直す）設定にしてください。

### 1-6. 疎通確認（health）

サーバーの外側の住所で確認します（あなたの作業環境からで構いません）。

```bash
curl -s https://YOUR_DOMAIN/agent/v1/health \
  -H "Authorization: Bearer <エージェント用トークン>"
```

→ `{"ok": true, "service": "house-link-relay", "queued": 0}` が返れば、
ドメイン・証明書・Caddy・relay の一連が通っています。

---

## 手順2：アプリのビルド

### 2-1. ソースを置き、自分の値を入れる

- このキットの `app/` フォルダを、そのままビルド場所にしてください。
- **ファイルの構成はそのままにしてください。** `app/` の中身一式
  （`*.java`、`res/`、`AndroidManifest.xml` など）を、フォルダ構成を
  変えずにそのまま置きます。`build.sh` は `app/` 直下の `*.java` を
  コンパイルする前提で書かれているので、`src/` のようなサブフォルダを
  作ってソースを移したりしないでください。
- 置き換えるものは次の3点です（`YOUR_DOMAIN` の一括置換が確実です）。
  1. `app/build.sh` の `DOMAIN="YOUR_DOMAIN"` → 自分のドメイン
  2. `app/AndroidManifest.xml` の `android:host="YOUR_DOMAIN"` → 自分のドメイン
     （起こすリンクの関連付けに使います。build.sh 側と必ず一致させてください）
  3. `app/device-token.txt` を新規に作り、手順1で生成した**端末用トークン**を
     1行で入れてください（見本は `device-token.txt.example`）。
- パッケージ名は `jp.kinako.houseplus` のままにしてください
  （assetlinks.json との対応のためです。変えたい場合は、manifest と
  assetlinks.json の両方を同じ名前に変えてください）。

### 2-2. ビルドする

```bash
cd app
chmod +x build.sh
./build.sh
```

- 署名鍵（`personal.keystore`）は初回ビルド時にその場で自動生成されます。
  **この鍵はビルドした人のもの**です。他人の鍵で署名した APK は配らないでください。
  更新版を出すときは同じ鍵が必要なので、鍵ファイルはユーザーの環境に保管してください。
- **署名鍵のバックアップ（必須）**：`app/personal.keystore` を、パスワード
  マネージャの添付ファイルや別の安全な記録媒体など、失くさない場所へ
  コピーして保管してください。この鍵を失くすと、更新版の APK を
  「同じアプリの更新」としてインストールできなくなり、アプリを
  入れ直す（各タブのログインもやり直し）ことになります。
- 成功すると `app/out/house-plus.apk` ができます。
- ビルドの最後に、署名証明書の情報（`Signer #1 certificate SHA-256 digest`）が
  表示されます。**この SHA-256 の値を控えてください。** 次の 2-3 で使います。

### 2-3. assetlinks.json を作ってサーバーに置く

起こすリンク（`https://YOUR_DOMAIN/wake`）をタップしたとき、スマホが
「このリンクはハウス＋で開く」と判断するための関連付けファイルです。

1. キットの `relay/assetlinks.json.template` を使い、`YOUR_CERT_SHA256_FINGERPRINT` を
   2-2 で控えた SHA-256 の値（コロン区切り大文字）に置き換えてください。
   なお、ビルドの最後に表示される digest は「コロンなし・小文字」の英数字列です。
   そのまま貼らず、次の1行でコロン区切り大文字に変換してから使ってください。

   ```bash
   echo '<控えた digest>' | sed 's/../&:/g; s/:$//' | tr 'a-f' 'A-F'
   ```
2. できあがったものを、サーバーの `~/www/.well-known/assetlinks.json` に置いてください。
3. 確認します：

```bash
curl -s https://YOUR_DOMAIN/.well-known/assetlinks.json
```

→ 置いた JSON がそのまま返れば OK です（Content-Type は application/json が理想）。

### 2-4. ユーザーに渡す

- **APK は本人だけのものです。** ビルドした APK には端末用トークンが
  平文で含まれています。APK は分解（逆コンパイル）すれば中身を
  取り出せるため、トークンも取り出されてしまいます。APK を他人に
  渡したり、公開の場所に置いたりしないでください
  （詳しくは「安全上の注意」）。
- APK をユーザーがスマホで開ける形（ダウンロードリンク等）で渡し、
  「提供元不明アプリのインストール許可が必要な場合がある」ことを伝えてください。
- インストール後、ユーザーが各タブで自分の Muse アカウントにログインすれば、
  ハウスとしては使える状態になります。タブ名は長押しで変更できます。

---

## 手順3：コネクタ登録

リンクブラウザを使わせたいタブの Muse に、コネクタを登録してもらいます。
**アカウントごとに1回ずつ**必要です（タブが違えば別アカウントなので、それぞれ登録します）。

1. ユーザーに、対象タブのチャットを開いてもらってください。
2. 同梱の `CONNECTOR_INSTRUCTIONS.md` の「B. 完成文」を、`YOUR_DOMAIN` を
   自分のドメインに置き換えたうえで、ユーザーにそのチャットへ貼ってもらってください
   （Muse 側で貼り付け文を用意して、ユーザーにコピー＆ペーストしてもらう形でも構いません）。
   - 「B. 完成文」は**新規登録用**です。すでに登録済みのタブに使い方の変更
     （起こすリンクは予備でよい、という連絡）だけを伝える場合は、
     同ファイルの「A. 追記文」を使ってください。間違えないよう注意してください。
3. 登録の途中でトークンを聞かれたら、ユーザーが**エージェント用トークン**
   （手順1の token.txt の中身）をセキュリティカードに入力します。
   端末用トークンと間違えないよう案内してください。

---

## 手順4：動作確認

### 4-1. 疑似端末テスト（実機の前に、サーバー側だけで確認する）

アプリの代わりに、curl で「端末のふり」をして命令が流れるか確認します。

```bash
# (a) 端末の代わりに待ち受ける（この窓は開いたままにする）
curl -s https://YOUR_DOMAIN/device/v1/poll \
  -H "Authorization: Bearer <端末用トークン>"

# (b) 別の窓で、Muse の代わりに命令を送る
curl -s -X POST https://YOUR_DOMAIN/agent/v1/cmd \
  -H "Authorization: Bearer <エージェント用トークン>" \
  -H "Content-Type: application/json" \
  -d '{"op":"open","args":{"url":"https://example.com"}}'
# → {"id":"...","status":"queued"} が返り、(a) の窓に命令が届けば中継は正常

# (c) (a) で届いた id に対して、端末の代わりに結果を返す
curl -s -X POST https://YOUR_DOMAIN/device/v1/result \
  -H "Authorization: Bearer <端末用トークン>" \
  -H "Content-Type: application/json" \
  -d '{"id":"<届いたid>","ok":true,"data":{"title":"Example Domain","url":"https://example.com/"}}'

# (d) 結果を取りに行く
curl -s "https://YOUR_DOMAIN/agent/v1/result?id=<id>" \
  -H "Authorization: Bearer <エージェント用トークン>"
# → {"status":"done", ...} になっていれば一往復が成立
```

- (a) の待ち受けは約25秒でタイムアウトし、`{"cmd": null}` が返って終わります。
  その場合は (a) をもう一度実行して、待ち直してください。
  (b) の命令は、(a) が待っている間に送るのが確実です
  （命令は中継のキューに残るので、多少の前後は問題ありません）。

### 4-2. 実機テスト

1. スマホでハウス＋を開き、下のバーの「リンク」画面を開いてください。
   状態表示が「中継に接続中（命令待ち）」になり、「リンク待機」が ON であることを
   確認してください（アプリを開くと自動で命令待ちに入る設計です）。
2. タブに戻り、そのタブの Muse に頼んでください：
   「open で https://example.com を開いて、read で本文の最初の1文を教えて」
3. リンク画面に example.com が表示され、Muse が本文の最初の1文
   （This domain is for use in documentation examples...）を答えれば成功です。
4. うまくいったら、tap（「Learn more」を押す）、type＋submit（検索サイトで検索）なども
   順に試してください。

---

## 安全上の注意（ユーザーにも伝えてください）

- **トークンは必ず自分のものを生成する。** このキットに本物のトークンは
  含まれていません。他人のトークンを使う・自分のトークンを公開するのは厳禁です。
  トークンを知っている人は、その中継へ命令を送れます。
- **APK には端末用トークンが平文で入っています。** APK は分解
  （逆コンパイル）すれば中身を取り出せる作りなので、トークンも一緒に
  取り出されてしまいます。ビルドした APK を他人に渡さないでください。
  スマホの紛失にも注意してください。
  トークンが漏れた疑いがあるときは、手順1の方法でトークンを作り直し、
  アプリを再ビルドして入れ直してください（サーバー側のトークンを
  差し替えた時点で、古いトークンは無効になります）。
- **命令と結果は自分のサーバーを通ります。** ページの本文やスクリーンショットが
  中継サーバーを通り、結果はサーバーのメモリ上に最大2時間残ります。
  token.txt などのファイル権限は 600 にしてください。サーバーを他人と
  共用していて、そのサーバーの他の利用者がプロセスやログを見られる
  環境では、読んだページの内容も見られうる前提で使ってください。
  共用してよいのはサーバーの場所だけで、トークン自体は他人と共有しないでください。
- **スクリーンショットにも注意。** screenshot は今の画面をそのまま撮影します。
  公開ページであっても、画面に名前・住所・注文内容などの個人情報が
  表示されている状態では撮らないでください。
- **リンクブラウザは全アカウント共用の1台です。** タブ側（muse.ai）は
  アカウントごとに分かれていますが、リンクブラウザは1台だけなので、
  あるアカウントの Muse がログインした状態は、他のアカウントの Muse が
  次に使うときにも引き継がれます。同時に使うと命令が取り合いになることもあります。
- **ログインが必要な大切なページには使わない。** 銀行・メール・決済などの
  ページを開かせないでください。公開ページを読む・調べる用途が前提です。
- 署名鍵（personal.keystore）を失くすとアプリの更新ができなくなります。大切に保管してください。
- これは非公式の仕組みです。利用は自己責任でお願いします。

## 困ったときの切り分け

- **コネクタ登録で住所がはじかれる**
  → `*.sslip.io` のような IP 由来の名前や、生の IP アドレスは
  「公開 DNS 名ではない」とはじかれた実績があります。DuckDNS のような
  通常のドメイン名を使ってください。Cloudflare のクイックトンネル
  （`*.trycloudflare.com`）は bot 判定でブロックされた実績があります。
- **証明書が取れない／HTTPS で開けない**
  → ドメインの向き先 IP がサーバーと合っているか、80/443 が外から届くか
  （ファイアウォール、クラウドのセキュリティ設定）、Caddy が起動しているかを
  順に確認してください。一般ユーザーで Caddy を動かす場合はポート許可が
  要ることがあります。
- **health が返らない**
  → サーバーの内側から `curl http://127.0.0.1:18797/agent/v1/health`
  （トークン付き）で relay 単体を確認 → ダメなら `~/house-link/relay.log` を見る。
  relay が正常で外からダメなら、Caddy 側の問題です。
- **命令が queued のまま変わらない（アプリが眠っている）**
  → リンク画面で「リンク待機」が ON か確認。スマホの設定で、このアプリを
  電池の最適化の対象外にすると安定します。それでもダメな時は、Muse に
  起こすリンク（`https://YOUR_DOMAIN/wake`）を見せてもらい、タップして
  起こし直してください。
- **結果が unknown id になる**
  → 結果の保持は最大2時間です。間が空きすぎたら、命令を送り直してください。
- **起こすリンクをタップしてもアプリが開かない**
  → `https://YOUR_DOMAIN/.well-known/assetlinks.json` が正しく見えているか、
  中の指紋が今の APK の署名と一致しているかを確認してください。
  初回は「開くアプリの選択」が出ることがあります。その場合はハウス＋を選んでください。
- **命令の取り合いになる**
  → 同じ中継に、リンクブラウザのアプリを複数同時に接続しないでください
  （接続する端末は1台が前提です）。
- **Play Protect に警告される**
  → この設計では、スマホの再起動で勝手に起動する仕組み（BOOT_COMPLETED）は
  入れていません。警告が出た場合は、入手元が自分のビルドであることを確認のうえ、
  ユーザー自身の判断で進めてください。
- **javac の文字コードエラー** → build.sh は `-encoding UTF-8` を付けています。再確認してください。
- **aapt2 や d8 が見つからない** → SDK の配置（前提条件）と build-tools のバージョンを確認してください。
