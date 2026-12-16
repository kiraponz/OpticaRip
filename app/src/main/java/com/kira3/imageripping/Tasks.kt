package com.kira3.imageripping

import android.util.Log
import com.kira3.imageripping.rip.ChdResult
import com.kira3.imageripping.rip.ConflictStage
import com.kira3.imageripping.rip.OverwriteChoice
import com.kira3.imageripping.rip.RipProgress
import com.kira3.imageripping.rip.RipResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 実行中の診断・吸い出しの状態。吸い出しはサービスで動くので、画面とはここを介してやり取りする。
 * 同時に動かせるのは1つだけ。
 */
object Tasks {
    enum class Kind { DIAGNOSTICS, RIP, VERIFY, CONVERT }

    /** 吸い出しの終わり方。画面は次の処理が始まるか閉じられるまで、これを結果として見せる。 */
    sealed interface Outcome {
        data class Success(val result: RipResult) : Outcome
        data class Failed(val message: String) : Outcome
        data object Cancelled : Outcome
    }

    data class State(
        val kind: Kind? = null,
        val running: Boolean = false,
        val progress: RipProgress? = null,
        val lines: List<String> = emptyList(),
        /** 画面での回答を待っている問い合わせ。 */
        val question: OverwriteQuestion? = null,
        val outcome: Outcome? = null,
        val conversion: ChdResult? = null,
        /** 新しい処理を始めるたびに増える。画面はこれが変わったらログ表示をクリアする。 */
        val generation: Int = 0,
    )

    /** 同名のファイルがあるときの問い合わせ。 */
    class OverwriteQuestion(val conflicts: List<String>, val stage: ConflictStage) {
        internal val answer = CompletableDeferred<OverwriteChoice>()
    }

    private const val TAG = "OpticaRip"
    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    val isRunning get() = mutableState.value.running

    /** 何も動いていなければ [kind] を開始状態にして true を返す。 */
    @Synchronized
    fun begin(kind: Kind): Boolean {
        val current = mutableState.value
        if (current.running) return false
        mutableState.value = State(kind = kind, running = true, generation = current.generation + 1)
        return true
    }

    fun log(line: String) {
        Log.d(TAG, line)
        mutableState.update { it.copy(lines = it.lines + line) }
    }

    fun progress(progress: RipProgress) {
        mutableState.update { it.copy(progress = progress) }
    }

    /** 画面に問い合わせを出し、回答を待つ。待っている間に中止されたら問い合わせを取り下げる。 */
    suspend fun askOverwrite(conflicts: List<String>, stage: ConflictStage): OverwriteChoice {
        val question = OverwriteQuestion(conflicts, stage)
        mutableState.update { it.copy(question = question) }
        try {
            return question.answer.await()
        } finally {
            mutableState.update { if (it.question === question) it.copy(question = null) else it }
        }
    }

    fun answer(question: OverwriteQuestion, choice: OverwriteChoice) {
        question.answer.complete(choice)
    }

    fun end(outcome: Outcome? = null, conversion: ChdResult? = null) {
        mutableState.update { it.copy(running = false, question = null, outcome = outcome, conversion = conversion) }
    }

    fun dismissConversion() {
        mutableState.update { it.copy(conversion = null) }
    }

    fun dismissOutcome() {
        mutableState.update { it.copy(outcome = null) }
    }
}
