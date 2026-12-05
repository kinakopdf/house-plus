# 中継サーバー（relay）設置の補足

このフォルダは、サーバー側に置く部品一式です。全体の手順は
キット本体の `BUILD_WITH_MUSE.md`（手順1）を見てください。
ここは各ファイルの役割と、運用の細かい話だけをまとめます。

## ファイルの役割

| ファイル | 役割 |
|---|---|
| `relay.py` | 中継本体（Python 3、標準ライブラリのみ）。127.0.0.1:18797 で待ち受ける |
| `restart-relay.sh` | relay の起動・再起動用スクリプト |
| `Caddyfile.template` | Caddy の設定テンプレート（HTTPS 化と振り分け） |
| `assetlinks.json.template` | 起こすリンクの関連付けファイルのテンプレート |
| `wake.html` | 起こすリンクがブラウザで開いてしまった時の案内ページ |
| `token.txt.example` | エージェント用トークンの置き場所の見本（本物は自分で作る） |
| `device-token.txt.example` | 端末用トークンの置き場所の見本（本物は自分で作る） |

## サーバー上の配置（想定）

```
~/house-link/
  relay.py
  restart-relay.sh
  token.txt          ← 自分で生成したエージェント用トークン
  device-token.txt   ← 自分で生成した端末用トークン
  relay.log          ← 起動するとできるログ
~/www/
  wake.html
  .well-known/assetlinks.json
~/Caddyfile
```

## relay.py の仕様メモ

- エージェント側（Muse のコネクタから呼ばれる）: `/agent/v1/*`
  - 認証は `Authorization: Bearer <token.txt の中身>`
  - `GET /agent/v1/health` … 死活確認
  - `POST /agent/v1/cmd` … 命令を預ける（op は open/title/read/tap/type/submit/screenshot/back のみ）
  - `GET /agent/v1/result?id=...` … 結果を取りに来る
  - `GET /agent/v1/title?url=...` … URL のページ題名だけを返す（初期の疎通確認用）
- 端末側（スマホアプリから接続される）: `/device/v1/*`
  - 認証は `Authorization: Bearer <device-token.txt の中身>`
  - 通常は WebSocket (`/device/v1/ws`) で常時接続し、命令が来たら即座に送る
  - WebSocket が使えない時は HTTP ロングポーリング (`/device/v1/poll`) に自動で落ちる
- 状態は全部メモリの中だけ。再起動すると預かっている命令と結果は消える。
- 結果は最大2時間保持される（スマホ側の遅延に備えた長さ）。それを過ぎると消える。

## 運用の細かい話

- relay は root で動かす必要はありません。一般ユーザーで十分です。
- 常駐させたい場合は、systemd のユーザーユニットにするか、サーバー再起動後に
  `restart-relay.sh` を実行してください（このキットでは nohup 起動を基本にしています）。
- Caddy は systemd 等で常駐させるのが普通です（公式の導入手順に従ってください）。
- トークンのファイルは他人が読めないようにしておくのが無難です
  （例: `chmod 600 token.txt device-token.txt`）。
- ログは relay.log に出ます。困ったときはまずここを見るのが早道です。
