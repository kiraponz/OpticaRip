package com.kira3.imageripping

import android.content.Context
import androidx.annotation.StringRes

/** Context を持たないクラス（rip/・drive/ など）から文字列リソースを引くための入口。 */
object AppText {
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun get(@StringRes id: Int, vararg args: Any?): String =
        appContext?.getString(id, *args) ?: "string#$id" // 単体テストなど Application なしで動くとき
}

fun t(@StringRes id: Int, vararg args: Any?): String = AppText.get(id, *args)
