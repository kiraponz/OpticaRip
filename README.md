# OpticaRip

English | [日本語](#日本語)

## English

OpticaRip is an Android app that rips CDs and DVDs from a USB optical drive connected to your device via OTG.
Its main purpose is preserving game discs, and it produces images in the same format as [Redump](http://redump.org/).

No PC and no drivers are needed. The app drives the optical drive by sending SCSI / MMC commands directly over USB Mass Storage (Bulk-Only Transport).

### Features

- **CD ripping**: one BIN per track plus a CUE (Redump format)
  - Finds the combined offset (the drive's read offset plus the disc's write offset) from the data sectors and corrects audio tracks with it
  - Detects protections that deliberately corrupt subchannel Q (such as PS1 LibCrypt) and writes them to an SBI file
- **DVD ripping**: ISO
- **Dreamcast GD-ROM ripping**: with a supported drive (`HL-DT-ST DVDRAM GT40N`, FW `1.00`), automatically rips the full disc (LD + HD areas) using volatile RAM only — no firmware flashing and no swap trick
  - When a matching Dreamcast Redump DAT is loaded, automatically converts and verifies as Redump-format BIN / CUE; otherwise falls back to GDI format (unsupported drives can only read the LD area)
  - Supports offline GDI → Redump BIN / CUE conversion from saved GDI folders
- **Redump verification**: the app computes CRC32, MD5 and SHA-1. It compares the track count, order, SHA-1 and available sizes against the DAT from redump.org. When a disc matches, it can also save the files under the Redump title. Saved discs can also be verified individually, by folder, or all at once
- **System and serial detection**: recognizes PlayStation, PlayStation 2, Sega Saturn, Dreamcast, Sega CD / Mega CD, PC Engine CD-ROM², PC-FX, 3DO, Neo Geo CD and CD-i, and uses the serial number and similar information in the file names
- **CHD conversion**: converts ripped BIN / CUE, ISO, or Dreamcast GD-ROM (Redump BIN / CUE and GDI, using `CHGD` metadata) files to CHD (v5, zlib compression) in the background. The app reads the saved CHD back and checks its SHA-256 against the encoded output before offering to delete source files. Keep SBI files separately.
- **Drive diagnostics**: checks which commands and read methods the connected drive supports, including GD-ROM ripping support on compatible drives

### Requirements

- An Android 10 (API 29) or later device that supports USB OTG
- A USB CD / DVD drive (USB Mass Storage class). Full Dreamcast GD-ROM ripping currently requires `HL-DT-ST DVDRAM GT40N` (FW `1.00`)
- If the drive draws a lot of power (including GT40N), a self-powered USB hub or an OTG adapter that can supply power

### Usage

1. Connect the drive via OTG and allow USB access
2. Choose a destination folder
3. To verify against Redump, download the Datfile (ZIP) for each system from the Downloads page of redump.org and load it with "Add DAT" (ZIP files can be loaded as they are)
4. Insert a disc and tap "Start ripping"

A signed APK is available on the [Releases](https://github.com/kiraponz/OpticaRip/releases) page. The app supports English and Japanese.

### Build

Open the project in Android Studio, or build with the following command.

```bash
./gradlew assembleDebug
```

Unit tests:

```bash
./gradlew testDebugUnitTest
```

### Notice

This app is intended for backing up and preserving discs that you own.
It has no feature to remove copy protection or encryption (such as DVD-Video CSS).
Follow the laws of your country or region when handling the images you create.

PlayStation, Sega Saturn and other names are trademarks of their respective owners. This app is not affiliated with those owners.

### License

Copyright (C) 2026 kiraponz

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
See [LICENSE](LICENSE) for details.

---

## 日本語

USB の光学ドライブを Android 端末に OTG でつなぎ、CD / DVD を吸い出すアプリです。
ゲームディスクの保存を主な目的とし、[Redump](http://redump.org/) と同じ形式でイメージを作ります。

PC もドライバも要りません。アプリが USB Mass Storage（Bulk-Only Transport）の上で SCSI / MMC コマンドを直接送ってドライブを動かします。

### 機能

- **CD の吸い出し**: トラックごとの BIN と CUE（Redump 形式）
  - データセクタから結合オフセット（ドライブの読み取りオフセット + ディスクの書き込みオフセット）を求めて、音声トラックを補正します
  - サブチャネル Q を意図的に壊した保護（PS1 の LibCrypt）を検出し、SBI ファイルに書き出します
- **DVD の吸い出し**: ISO
- **ドリームキャスト GD-ROM の吸い出し**: 対応ドライブ（`HL-DT-ST DVDRAM GT40N`、FW `1.00`）接続時に、ファームウェア書き換え無し・スワップ無し（揮発性 RAM のみ）でフルディスク（LD + HD 全域）を自動で吸い出します
  - 一致するドリームキャストの Redump DAT を読み込んでいれば Redump 形式の BIN / CUE へ自動変換・照合し、未登録・不一致時は GDI 形式で保存します（非対応ドライブでは LD 領域のみ吸い出し可能です）
  - 保存済みの GDI フォルダからドライブ不要で Redump BIN / CUE へ変換するオフライン変換（メニュー「GDI → Redump 変換」）にも対応しています
- **Redump との照合**: CRC32 / MD5 / SHA-1 を計算し、トラック数、順序、SHA-1、サイズ（記載がある場合）を redump.org の DAT と照合します。一致したらタイトル名で保存することもできます。保存済みディスクは個別・フォルダ指定・一括での照合に対応しています
- **機種と型番の判定**: PlayStation、PlayStation 2、セガサターン、ドリームキャスト、メガCD、PCエンジン CD-ROM²、PC-FX、3DO、ネオジオCD、CD-i を見分け、型番などをファイル名に使います
- **CHD への変換**: 吸い出した BIN / CUE、ISO、ドリームキャスト GD-ROM（Redump BIN / CUE および GDI、`CHGD` 形式）をバックグラウンドで CHD（v5、zlib 圧縮）に変換します。保存した CHD を読み戻し、変換時の SHA-256 と一致した場合に元ファイルを削除するか確認します。SBI は別途保管してください。
- **ドライブの診断**: 接続したドライブが対応しているコマンドや読み取り方法、GD-ROM 吸い出し対応可否を調べます

### 必要なもの

- Android 10（API 29）以降で、USB OTG に対応した端末
- USB 接続の CD / DVD ドライブ（USB Mass Storage クラスのもの）。ドリームキャスト GD-ROM のフル吸い出しには現在 `HL-DT-ST DVDRAM GT40N`（FW `1.00`）が必要です
- ドライブの消費電力が大きい場合（GT40N を含む）は、セルフパワーの USB ハブか、給電できる OTG アダプタ

### 使い方

1. ドライブを OTG で接続し、USB の使用を許可します
2. 保存先のフォルダを選びます
3. Redump と照合したい場合は、redump.org の Downloads ページで機種ごとの Datfile（ZIP）をダウンロードし、「DAT追加」で読み込みます（ZIP のままで構いません）
4. ディスクを入れて「吸い出し開始」を押します

署名済みの APK は [Releases](https://github.com/kiraponz/OpticaRip/releases) ページからダウンロードできます。アプリは日本語と英語に対応しています。

### ビルド

Android Studio でプロジェクトを開くか、次のコマンドでビルドします。

```bash
./gradlew assembleDebug
```

単体テスト:

```bash
./gradlew testDebugUnitTest
```

### 注意

このアプリは、自分が持っているディスクのバックアップや保存のためのものです。
コピーガードや暗号化（DVD-Video の CSS など）を解除する機能はありません。
吸い出したイメージの扱いは、お住まいの国や地域の法律に従ってください。

PlayStation、セガサターンなどの名前は、それぞれの権利者の商標です。このアプリは、それらの権利者とは関係ありません。

### ライセンス

Copyright (C) 2026 kiraponz

このプログラムはフリーソフトウェアです。GNU General Public License（バージョン3、またはそれ以降の任意のバージョン）の条件のもとで、再配布や改変ができます。
詳しくは [LICENSE](LICENSE) を見てください。
