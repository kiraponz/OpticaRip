package com.kira3.imageripping.rip

/**
 * CD-ROM セクタ（2352バイト）の誤り訂正符号（ECC）。ECMA-130 附属書A の定義どおりに計算する。
 * CHD は、計算し直して一致するセクタについては、同期バイトとこの276バイトを省いて持つ。
 *
 * ヘッダ（同期バイトの直後）から先を16ビットの語 0, 1, 2, … の並びとみなす。語の上位バイトと下位バイトは
 * 別々の符号語として扱う。データは語 0〜1031、P パリティは語 1032〜1117、Q パリティは語 1118〜1169。
 * - P ベクトル Np（0〜42）: 語 43·m + Np（m = 0〜25）。最後の2語がパリティ。
 * - Q ベクトル Nq（0〜25）: 語 (44·m + 43·Nq) mod 1118（m = 0〜42）と、語 1118 + Nq、1144 + Nq。
 * どちらも GF(2^8)（原始多項式 x^8 + x^4 + x^3 + x^2 + 1）上の RS(n, n-2) 符号で、
 * 検査式 Σ v_i = 0 と Σ α^(n-1-i) v_i = 0 を満たすようにパリティを決める。
 *
 * Mode 2 では、ヘッダ（語 0 と 1）を0とみなして計算する。
 */
object CdEcc {
    const val SECTOR = 2352
    private const val SYNC = 12
    private const val P_OFFSET = 0x81C
    private const val P_BYTES = 172
    private const val Q_BYTES = 104
    private const val MODE_OFFSET = 15
    private const val HEADER_WORDS = 2

    /** 同期バイトの並び（00 FF×10 00）。 */
    private val SYNC_PATTERN = ByteArray(SYNC) { if (it == 0 || it == SYNC - 1) 0 else -1 }

    private val P_VECTORS = Array(43) { n -> IntArray(26) { m -> 43 * m + n } }
    private val Q_VECTORS = Array(26) { n ->
        IntArray(45) { m ->
            when (m) {
                43 -> 1118 + n
                44 -> 1144 + n
                else -> (44 * m + 43 * n) % 1118
            }
        }
    }

    private val exp = IntArray(510)
    private val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            exp[i + 255] = x
            log[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    private const val ALPHA = 2
    private val ALPHA_SQUARED = mul(ALPHA, ALPHA)

    /** 1 / (1 + α)。 */
    private val INVERSE_ONE_PLUS_ALPHA = exp[255 - log[1 xor ALPHA]]

    fun hasSync(data: ByteArray, offset: Int): Boolean {
        for (i in 0 until SYNC) if (data[offset + i] != SYNC_PATTERN[i]) return false
        return true
    }

    /** [offset] からのセクタのECCが、データから計算した値と一致するか。 */
    fun verify(data: ByteArray, offset: Int): Boolean =
        parities(data, offset, P_VECTORS, write = false) && parities(data, offset, Q_VECTORS, write = false)

    /** 同期バイトとECCを書き戻す（[strip] の逆）。Q は P パリティも含めて計算するので P が先。 */
    fun restore(data: ByteArray, offset: Int) {
        System.arraycopy(SYNC_PATTERN, 0, data, offset, SYNC)
        parities(data, offset, P_VECTORS, write = true)
        parities(data, offset, Q_VECTORS, write = true)
    }

    /** 同期バイトとECCを0にする。 */
    fun strip(data: ByteArray, offset: Int) {
        data.fill(0, offset, offset + SYNC)
        data.fill(0, offset + P_OFFSET, offset + P_OFFSET + P_BYTES + Q_BYTES)
    }

    /**
     * [vectors] の各ベクトルについて最後の2語のパリティを求め、[write] なら書き込み、
     * そうでなければ書かれている値と比べる。
     */
    private fun parities(data: ByteArray, offset: Int, vectors: Array<IntArray>, write: Boolean): Boolean {
        val base = offset + SYNC
        val zeroHeader = data[offset + MODE_OFFSET].toInt() == 2
        for (words in vectors) {
            val count = words.size - 2
            for (half in 0..1) {
                // sum = Σ v_i、weighted = Σ α^(n-1-i) v_i（データの部分だけ）
                var sum = 0
                var weighted = 0
                for (i in 0 until count) {
                    val word = words[i]
                    val v = if (zeroHeader && word < HEADER_WORDS) 0 else data[base + 2 * word + half].toInt() and 0xFF
                    sum = sum xor v
                    weighted = mul(weighted, ALPHA) xor v
                }
                weighted = mul(weighted, ALPHA_SQUARED)
                // 検査式 sum + p + q = 0、weighted + α·p + q = 0 を解く
                val p = mul(sum xor weighted, INVERSE_ONE_PLUS_ALPHA)
                val q = sum xor p
                val pAt = base + 2 * words[count] + half
                val qAt = base + 2 * words[count + 1] + half
                if (write) {
                    data[pAt] = p.toByte()
                    data[qAt] = q.toByte()
                } else if ((data[pAt].toInt() and 0xFF) != p || (data[qAt].toInt() and 0xFF) != q) {
                    return false
                }
            }
        }
        return true
    }
}
