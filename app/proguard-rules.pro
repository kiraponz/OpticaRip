# 端末ROM側に同名パッケージ(kotlin.collections など)があるとリネーム後のクラスが
# アクセス不可になり起動時にクラッシュするため、Kotlin標準ライブラリは改名しない
-keepnames class kotlin.** { *; }
-keepnames class kotlinx.** { *; }
-keeppackagenames kotlin.**
-keeppackagenames kotlinx.**
