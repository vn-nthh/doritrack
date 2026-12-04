[English](README.md) | 日本語

# Doritrack

Android スマホを、Windows または Linux 上の
[hololive Dreams (holodori)](https://store.steampowered.com/app/4282500/hololive_Dreams/)
向け低遅延 6 レーン・マルチタッチコントローラーとして使えるツールです。

タップ、ホールド、途切れないスライド、複数の指による同時押しをスマホで行い、PC 側の通常のキーボード入力（デフォルト `S D F J K L`）へ変換します。

> これは非公式のコミュニティ製ツールです。COVER Corp.、hololive production、QualiArts とは一切関係ありません。通常の OS キーボード入力を送るだけで、ゲームのプロセスを開いたり、読んだり、変更したりはしません。

## ダウンロード

公開済みの最新安定版は **v0.5.2** です（認証付き USB / Wi-Fi 接続、ペアリング、親指モード、切断からの高速復帰、任意の 2 ms 同一レーン連打間隔調整、スキーマ 2 診断機能を搭載）。PC アプリと Android アプリは**必ず同じリリース**をインストールしてください。

> **このブランチについての注意:** このリポジトリ内のドキュメントは、開発中の **v0.6（`protocol-v6`）** 実装を基準に記述しています。v0.6 では 1-RTT セッション開始、マルチフレームレコード、選択的 ACK により通信負荷を削減し、以前の任意筆圧フィルターを廃止しました。プロトコル v6 は v0.5.x と通信互換性がありません（v0.6 リリース時は両端末を同時に更新してください）が、v0.5.x で完了したペアリングはそのまま引き継げます。

- [Windows アプリ（v0.5.2 ポータブル ZIP）](https://github.com/vn-nthh/doritrack/releases/download/v0.5.2/Doritrack-v0.5.2-windows-x64.zip)
- [Android アプリ（v0.5.2 署名済み APK）](https://github.com/vn-nthh/doritrack/releases/download/v0.5.2/Doritrack-v0.5.2-android.apk)
- [v0.5.2 リリースノート](https://github.com/vn-nthh/doritrack/releases/tag/v0.5.2)
- **Linux:** ビルド済みアーカイブはまだ配布していません。`x86_64` Linux でのビルド・セットアップ方法は [Linux セットアップガイド（英語）](docs/guides/linux-setup.md) を参照してください。
- **Microsoft Store:** MSIX 形式での配布については [Microsoft Store パッケージング（英語）](packaging/MICROSOFT_STORE.md) を参照してください。

Windows のポータブル ZIP には Windows アプリと関連ファイルのみが含まれます。Android APK は同じリリースページから別途ダウンロードしてください。

**v0.4.x や初期のデバッグ署名アルファ版からの更新:** 旧 APK を一度アンインストールしてからリリース署名済み APK をインストールし、再ペアリングしてください（アンインストール時にスマホ側の設定とペアリングが消去されます）。v0.5.0 以降は同じリリース鍵で署名されており、上書き更新できます。

### 必要なもの

- Windows 10 / 11 PC、または `x86_64` Linux PC
- Android スマホ（Android 6.0 / API 23 以降）
- **データ通信対応 USB ケーブル**と Android の **USB テザリング**、または両端末が接続された同じプライベート **Wi-Fi / ローカルネットワーク**

USB デバッグ、スマホの root 化、専用 USB ドライバ、Android の位置情報権限は不要です。

## クイックスタート

### Windows

1. 同じリリースから Windows ZIP をダウンロードして展開し、Android APK をスマホにインストールします。
2. 接続を準備します。
   - **USB cable:** データ通信対応ケーブルで接続し、スマホの設定から **USB テザリング** をオンにします。
   - **Wi-Fi:** PC とスマホを同じプライベート LAN に接続します。
3. `HolodoriUsbController.exe` を開いて管理者権限の許可（管理者権限で動くゲームへの入力や、任意の USB ルート保護に必要）を行い、スマホでも **Doritrack** を開きます。
4. 両方の端末で **USB cable** または **Wi-Fi** の同じ接続方法を選びます。
5. 初回は両方で **Pair** を押します。PC に表示された 8 つの番号のレーンをスマホで順にタップし、スマホに **Pattern matched** と表示されたことを確認してから、PC で **Approve** を押します。次回からは USB / Wi-Fi のどちらでもペアリングが記憶されます。
6. 必要に応じて **Preferences** で 6 つのレーンキー（`S D F J K L`）やオプションを変更し、両方で **Start** を押します。
7. スマホ側でプレイエリアの位置・サイズを調整してロック（またはスマホの Preferences で **Thumb mode** を有効化）し、ゲームを開始します。
8. 終わったら **Stop** を押します。

### Linux

[Linux セットアップガイド（英語）](docs/guides/linux-setup.md) に従って初回の `/dev/uinput` グループ設定とファイアウォール設定を行ったあと、バンドルから `./HolodoriUsbController` を起動し、上記手順 4〜8 を進めてください（通常のプレイに `sudo` は不要です）。

## 主な機能

- **タップ・ホールド・スライド・同時押し:** Android の `MotionEvent` 履歴をすべて時系列順に送信し、通過した全レーンを途切れなく（次のレーンを押してから前を離す順で）入力します。複数指の同時押しはレーンごとに参照カウントで管理されます。
- **端レーンの保持:** 指がロック済みプレイエリアの少し外へずれても、離すまで最寄りの端レーンを押し続けます。
- **親指モード（Thumb mode）:** スマホ画面を左右 3 レーンずつに分割し、中央の隙間幅を調整できます。隙間をまたぐスライドもレーン 3 と 4 の境界で左右対称に連続して切り替わります。
- **安全な切断・復帰:** 切断時は押下中のキーを即座に解放し、再接続後に古いタッチが遅れて再生されるのを防ぎます。Windows ではコントローラーが異常終了した場合も、ランチャーが 6 つのレーンキーをすべて解放します。
- **認証付きローカル通信:** プロトコル v6 は Noise XX/IK と ChaCha20-Poly1305 でセッションを認証・暗号化します。認証のない旧 **Protocol v4** は USB 専用の明示的な移行オプションとしてのみ利用できます。

## コントローラー設定（Preferences）

- **Keys（`S D F J K L`）:** 各枠を選択して任意の英数字 1 文字を入力します（6 つすべて重複不可）。ゲームを開く前にメモ帳などで動作を確認してください。
- **Don't use the phone's internet** *（USB cable のみ）*: USB テザリング中に PC がスマホのモバイル回線をインターネット接続として使わないようにし、Stop 時や異常終了後の再起動時に安全に元の設定へ復元します。Linux では NetworkManager 1.44 以降と `rndis_host` が必要で、再接続後は **Check again** を使います。
- **Separate fast same-lane taps (beta):** 同じレーンでの素早い連打や、ホールド中レーンへの別指タップを 2 ms 間隔で分離し、状態ポーリング型のゲームでも連打を認識しやすくします（スライドや別レーン同時押しは遅延させません）。
- **Save a latency report when stopping** *（デフォルトオフ）*: スキーマ 2 のセッション診断をメモリ上で収集し、**Stop** 後にのみファイルへ保存します。停止後に **Open report folder** から開けます。Android 側の **Preferences -> Diagnostics** も有効にすると端末間の突き合わせが可能です（[診断ガイド（英語）](docs/guides/diagnostics.md)）。
- **Protocol v4** *（USB cable のみ・デフォルトオフ）*: 認証なしの旧 USB モード。Wi-Fi では使用できません。
- **Paired phone -> Forget:** 記憶済みペアリングを削除し、別の端末とペアリングし直せます。

プレイ中のステータスは **Waiting for your phone…**、**Connected**、**Reconnecting…**（押下中キーはすでに解放済みのため Start の押し直し不要）、**Stopping…** と表示されます。

## トラブルシューティング

- **スマホが接続できない:** 充電専用ではなくデータ通信対応ケーブルか確認し、USB テザリングを入れ直してください。両端末が同じリリース版で、同じ接続方式を選び、**Start** 状態になっているか確認します。Wi-Fi の場合は同一プライベートサブネットでルーターの端末間通信（AP アイソレーション無効）を許可し、ファイアウォールで選択インターフェイスの UDP ポート `42825` を許可して、Doritrack の二重起動を閉じてください。
- **Windows ランチャーが開かない:** Microsoft Edge WebView2 Runtime（通常 Windows 10/11 に同梱）をインストールまたは更新してください。
- **メモ帳では効くがゲーム内で効かない:** Windows で `HolodoriUsbController.exe` 起動時の管理者権限プロンプトを許可してください。
- **同じレーンの素早い連打が抜ける:** PC 側の **Preferences -> Separate fast same-lane taps (beta)** をオンにして試してください。
- **ウイルス対策ソフトが警告を出す:** 署名のないポータブル実行ファイルは、Microsoft Defender の機械学習検知などで誤検知されることがあります。リリースページまたは ZIP 内の `SHA256SUMS.txt` と SHA-256 ハッシュを照合してください。
- **Linux での起動・入力トラブル:** `/dev/uinput` 権限、Wayland / NVIDIA 環境の回避策、NetworkManager 確認手順は [Linux トラブルシューティング（英語）](docs/guides/linux-setup.md#troubleshooting) を参照してください。
- **Android APK のインストールに失敗する（署名エラー）:** v0.4.x または初期のデバッグ署名アルファ版を一度アンインストールしてからリリース署名済み APK を入れ、再ペアリングしてください。

## ドキュメント一覧

英語の詳細ドキュメントは [`docs/README.md`](docs/README.md) に体系的にまとめています。

- **アーキテクチャ & エンジニアリング解説**（課題 -> 制約 -> 解決策 -> トレードオフ）:
  - [システムアーキテクチャ](docs/architecture.md)
  - [1. 入力セマンティクス](docs/engineering/input-semantics.md)
  - [2. トランスポートと低遅延設計](docs/engineering/transport-and-latency.md)
  - [3. セキュリティとペアリング](docs/engineering/security-and-pairing.md)
  - [4. ホスト OS 統合とテザリング分離](docs/engineering/host-os-and-tethering.md)
  - [5. 診断とレイテンシ検証](docs/engineering/diagnostics-and-validation.md)
- **プロトコル仕様:**
  - [プロトコル v6 仕様](docs/protocol/v6.md) /
    [v6 テストベクター](docs/protocol/v6-test-vectors.md)
  - 旧仕様: [プロトコル v5](docs/legacy/protocol-v5.md) /
    [v5 テストベクター](docs/legacy/protocol-v5-test-vectors.md) /
    [プロトコル v4](docs/legacy/protocol-v4.md)
- **ガイド & ポリシー:**
  - [Linux セットアップ](docs/guides/linux-setup.md) /
    [診断ガイド](docs/guides/diagnostics.md) /
    [プライバシーポリシー](PRIVACY.md)
- **開発・パッケージング:**
  - [Android アプリ開発ガイド](android-app/README.md) /
    [パッケージング概要](packaging/README.md) /
    [Android リリース署名](packaging/ANDROID_SIGNING.md) /
    [Microsoft Store (MSIX)](packaging/MICROSOFT_STORE.md)

## 開発者向け

ライブ入力経路は Rust ネイティブホスト（`native-host/`）、Java Android アプリ（`android-app/`）、Tauri v2 ランチャー（`tauri-launcher/`）、オフライン Python 診断ツール（`tools/`）で構成され、120 Hz の 1 フレーム（**8.333 ms**）を設計予算としています。

先に [Android リリース署名鍵](packaging/ANDROID_SIGNING.md) を設定してから、リリースバンドルをビルドします。

```powershell
# Windows ポータブル ZIP + 署名済み APK
.\packaging\build-experimental.ps1 `
  -CargoHome "$env:USERPROFILE\.cargo" `
  -JavaHome $env:JAVA_HOME `
  -AndroidSdk $env:ANDROID_SDK_ROOT
```

```sh
# Linux x86_64 バンドル
packaging/build-linux.sh
```

ネイティブホストのテスト実行:

```sh
cargo test --manifest-path native-host/Cargo.toml --all-targets
```

Android・ランチャー・ループバック遅延テストの実行方法は [システムアーキテクチャ](docs/architecture.md#building-and-running-tests-from-source) を参照してください。

## ライセンス

[MIT](LICENSE)。本ツールの利用は、ゲームの利用規約および競技ルールにも従います。
