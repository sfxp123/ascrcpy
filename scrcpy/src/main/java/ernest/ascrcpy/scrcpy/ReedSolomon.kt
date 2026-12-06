package ernest.ascrcpy.scrcpy

import java.util.Arrays

/**
 * Cauchy Reed-Solomon erasure code used by the GameScrcpy video sharding (SPEC 10.4).
 *
 * The server sends `k` data shards plus `m` parity shards per group; any `k` of the `k + m`
 * shards reconstruct the missing data shards, so a lost datagram does not corrupt the H.264
 * stream. Ported from the reference `protocol/ReedSolomon.java`.
 */
internal class ReedSolomon(private val dataShards: Int, private val parityShards: Int) {
    private val cauchy = ByteArray(dataShards * parityShards)

    init {
        require(dataShards >= 1 && parityShards >= 0 && dataShards + parityShards <= MAX_SHARDS) {
            "$dataShards + $parityShards shards (SPEC 10.4)"
        }
        for (i in 0 until parityShards) {
            for (j in 0 until dataShards) {
                cauchy[i * dataShards + j] = invert((dataShards + i) xor j).toByte()
            }
        }
    }

    fun encode(shards: Array<ByteArray>, length: Int) {
        for (i in 0 until parityShards) {
            val out = shards[dataShards + i]
            Arrays.fill(out, 0, length, 0)
            for (j in 0 until dataShards) {
                addScaled(out, shards[j], cauchy[i * dataShards + j].toInt() and 0xFF, length)
            }
        }
    }

    fun reconstruct(shards: Array<ByteArray>, present: BooleanArray, length: Int): Boolean {
        var dataMissing = false
        for (d in 0 until dataShards) {
            if (!present[d]) dataMissing = true
        }
        if (!dataMissing) return true

        val k = dataShards
        val used = IntArray(k)
        var count = 0
        var index = 0
        while (index < shards.size && count < k) {
            if (present[index]) used[count++] = index
            index++
        }
        if (count < k) return false

        val matrix = IntArray(k * k)
        val inverse = IntArray(k * k)
        for (t in 0 until k) {
            if (used[t] < k) {
                matrix[t * k + used[t]] = 1
            } else {
                for (c in 0 until k) {
                    matrix[t * k + c] = cauchy[(used[t] - k) * k + c].toInt() and 0xFF
                }
            }
            inverse[t * k + t] = 1
        }
        for (column in 0 until k) {
            var pivot = column
            while (matrix[pivot * k + column] == 0) pivot++
            if (pivot != column) {
                swapRows(matrix, k, pivot, column)
                swapRows(inverse, k, pivot, column)
            }
            val scale = invert(matrix[column * k + column])
            for (c in 0 until k) {
                matrix[column * k + c] = multiply(scale, matrix[column * k + c])
                inverse[column * k + c] = multiply(scale, inverse[column * k + c])
            }
            for (r in 0 until k) {
                val factor = matrix[r * k + column]
                if (r == column || factor == 0) continue
                for (c in 0 until k) {
                    matrix[r * k + c] = matrix[r * k + c] xor multiply(factor, matrix[column * k + c])
                    inverse[r * k + c] = inverse[r * k + c] xor multiply(factor, inverse[column * k + c])
                }
            }
        }
        for (d in 0 until k) {
            if (present[d]) continue
            val out = shards[d]
            Arrays.fill(out, 0, length, 0)
            for (t in 0 until k) {
                addScaled(out, shards[used[t]], inverse[d * k + t], length)
            }
        }
        return true
    }

    private companion object {
        const val MAX_SHARDS = 256

        val EXP = ByteArray(512)
        val LOG = IntArray(256)
        val MUL = Array(256) { ByteArray(256) }

        init {
            var value = 1
            for (power in 0 until 255) {
                EXP[power] = value.toByte()
                LOG[value] = power
                value = value shl 1
                if (value and 0x100 != 0) value = value xor 0x11D
            }
            for (power in 255 until 512) {
                EXP[power] = EXP[power - 255]
            }
            for (coefficient in 1 until 256) {
                val row = MUL[coefficient]
                val scale = LOG[coefficient]
                row[0] = 0
                for (at in 1 until 256) {
                    row[at] = EXP[scale + LOG[at]]
                }
            }
        }

        fun multiply(a: Int, b: Int): Int =
            if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]].toInt() and 0xFF

        fun invert(a: Int): Int = EXP[255 - LOG[a]].toInt() and 0xFF

        fun addScaled(out: ByteArray, input: ByteArray, coefficient: Int, length: Int) {
            if (coefficient == 0) return
            val row = MUL[coefficient]
            for (b in 0 until length) {
                out[b] = (out[b].toInt() xor row[input[b].toInt() and 0xFF].toInt()).toByte()
            }
        }

        fun swapRows(matrix: IntArray, width: Int, a: Int, b: Int) {
            for (c in 0 until width) {
                val held = matrix[a * width + c]
                matrix[a * width + c] = matrix[b * width + c]
                matrix[b * width + c] = held
            }
        }
    }
}
