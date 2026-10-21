# OpticaRip

USB の光学ドライブを Android 端末に OTG でつなぎ、CD / DVD を吸い出すアプリです。
ゲームディスクの保存を主な目的とし、[Redump](http://redump.org/) と同じ形式でイメージを作ります。

PC もドライバも要りません。アプリが USB Mass Storage（Bulk-Only Transport）の上で SCSI / MMC コマンドを直接送ってドライブを動かします。

## 機能

- **CD の吸い出し**: トラックごとの BIN と CUE（Redump 形式）
  - データセクタから結合オフセット（ドライブの読み取りオフセット + ディスクの書き込みオフセット）を求めて、音声トラックを補正します
  - サブチャネル Q を意図的に壊した保護（PS1 の LibCrypt）を検出し、SBI ファイルに書き出します
- **DVD の吸い出し**: ISO
- **Redump との照合**: redump.org の DAT を読み込むと、吸い出したファイルの CRC32 / MD5 / SHA-1 を照合します。一致したらタイトル名で保存することもできます
- **機種と型番の判定**: PlayStation、PlayStation 2、セガサターン、メガCD、PCエンジン CD-ROM²、PC-FX、3DO、ネオジオCD、CD-i を見分け、型番などをファイル名に使います
- **CHD への変換**: 吸い出した BIN / CUE や ISO を CHD（v5、zlib 圧縮）に変換します
- **ドライブの診断**: 接続したドライブが対応しているコマンドや読み取り方法を調べます

## 必要なもの

- Android 10（API 29）以降で、USB OTG に対応した端末
- USB 接続の CD / DVD ドライブ（USB Mass Storage クラスのもの）
- ドライブの消費電力が大きい場合は、セルフパワーの USB ハブか、給電できる OTG アダプタ

## 使い方

1. ドライブを OTG で接続し、USB の使用を許可します
2. 保存先のフォルダを選びます
3. Redump と照合したい場合は、redump.org の Downloads ページで機種ごとの Datfile（ZIP）をダウンロードし、「DAT追加」で読み込みます（ZIP のままで構いません）
4. ディスクを入れて「吸い出し開始」を押します

## ビルド

Android Studio でプロジェクトを開くか、次のコマンドでビルドします。

```bash
./gradlew assembleDebug
```

単体テスト:

```bash
./gradlew testDebugUnitTest
```

## 注意

このアプリは、自分が持っているディスクのバックアップや保存のためのものです。
コピーガードや暗号化（DVD-Video の CSS など）を解除する機能はありません。
吸い出したイメージの扱いは、お住まいの国や地域の法律に従ってください。

PlayStation、セガサターンなどの名前は、それぞれの権利者の商標です。このアプリは、それらの権利者とは関係ありません。

## ライセンス

Copyright (C) 2026 kiraponz

このプログラムはフリーソフトウェアです。GNU General Public License（バージョン3、またはそれ以降の任意のバージョン）の条件のもとで、再配布や改変ができます。
詳しくは [LICENSE](LICENSE) を見てください。
