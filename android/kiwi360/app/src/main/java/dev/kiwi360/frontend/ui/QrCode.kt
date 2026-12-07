// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color

/**
 * A QR code of [text], drawn dark on white with its quiet zone, for a phone to scan (a sign-in
 * page, say). Nothing is drawn if [text] doesn't fit [QrEncoder]'s versions.
 */
@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val modules = remember(text) { QrEncoder.encode(text) } ?: return
    Canvas(modifier) {
        val count = modules.size + QUIET * 2
        val cell = minOf(size.width, size.height) / count
        drawRect(Color.White, size = Size(cell * count, cell * count))
        for (y in modules.indices) for (x in modules.indices) {
            if (modules[y][x]) {
                // A hair over a cell, so no seams show between dark neighbours.
                drawRect(Color.Black, Offset((x + QUIET) * cell, (y + QUIET) * cell), Size(cell + 0.5f, cell + 0.5f))
            }
        }
    }
}

private const val QUIET = 4

/**
 * A small QR encoder (ISO/IEC 18004): byte mode, error correction level M, versions 1 to 10 (up to
 * 213 bytes, plenty for a URL). The mask with the lowest penalty is chosen, as the standard asks.
 */
internal object QrEncoder {
    /** [y][x], true for dark; null if [text] is too long. */
    fun encode(text: String): Array<BooleanArray>? {
        val data = text.toByteArray(Charsets.UTF_8)
        val version = (1..10).firstOrNull { data.size <= capacity(it) } ?: return null
        val codewords = interleave(version, dataCodewords(version, data))
        val size = version * 4 + 17
        val grid = Grid(size)
        grid.drawFunctionPatterns(version)
        grid.drawCodewords(codewords)
        var best: Array<BooleanArray>? = null
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val candidate = grid.masked(mask)
            drawFormat(candidate, size, mask)
            val penalty = penalty(candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                best = candidate
            }
        }
        return best
    }

    // ---- Codewords. ----

    /** Level M: error correction codewords per block, and (blocks, data codewords) groups. */
    private val BLOCKS = arrayOf(
        intArrayOf(10, 1, 16), intArrayOf(16, 1, 28), intArrayOf(26, 1, 44), intArrayOf(18, 2, 32),
        intArrayOf(24, 2, 43), intArrayOf(16, 4, 27), intArrayOf(18, 4, 31), intArrayOf(22, 2, 38, 2, 39),
        intArrayOf(22, 3, 36, 2, 37), intArrayOf(26, 4, 43, 1, 44),
    )

    private val ALIGNMENT = arrayOf(
        intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30), intArrayOf(6, 34),
        intArrayOf(6, 22, 38), intArrayOf(6, 24, 42), intArrayOf(6, 26, 46), intArrayOf(6, 28, 50),
    )

    private fun blockSizes(version: Int): List<Int> {
        val spec = BLOCKS[version - 1]
        return (1 until spec.size step 2).flatMap { List(spec[it]) { _ -> spec[it + 1] } }
    }

    private fun totalData(version: Int) = blockSizes(version).sum()

    /** Bytes that fit: the mode (4 bits) and the 8-bit count (versions 1 to 9; 16 bits from 10) go first. */
    private fun capacity(version: Int) = (totalData(version) * 8 - 4 - (if (version < 10) 8 else 16)) / 8

    private fun dataCodewords(version: Int, data: ByteArray): ByteArray {
        val bits = BitBuffer()
        bits.put(0b0100, 4)
        bits.put(data.size, if (version < 10) 8 else 16)
        data.forEach { bits.put(it.toInt() and 0xFF, 8) }
        val capacityBits = totalData(version) * 8
        bits.put(0, minOf(4, capacityBits - bits.size))
        bits.put(0, (8 - bits.size % 8) % 8)
        var pad = 0xEC
        while (bits.size < capacityBits) {
            bits.put(pad, 8)
            pad = pad xor 0xEC xor 0x11
        }
        return bits.bytes()
    }

    private fun interleave(version: Int, data: ByteArray): ByteArray {
        val ecLength = BLOCKS[version - 1][0]
        val generator = generator(ecLength)
        var offset = 0
        val blocks = blockSizes(version).map { length ->
            val block = data.copyOfRange(offset, offset + length)
            offset += length
            block to remainder(block, generator)
        }
        val out = ArrayList<Byte>()
        for (i in 0 until blocks.maxOf { it.first.size }) blocks.forEach { (d, _) -> if (i < d.size) out += d[i] }
        for (i in 0 until ecLength) blocks.forEach { (_, ec) -> out += ec[i] }
        return out.toByteArray()
    }

    // ---- Reed-Solomon over GF(256), polynomial 0x11D. ----

    private fun multiply(a: Int, b: Int): Int {
        var result = 0
        for (i in 7 downTo 0) {
            result = (result shl 1) xor ((result ushr 7) * 0x11D)
            result = result xor ((b ushr i and 1) * a)
        }
        return result
    }

    /** Coefficients of the generator polynomial of [degree], highest power first, without the leading 1. */
    private fun generator(degree: Int): IntArray {
        val result = IntArray(degree).also { it[degree - 1] = 1 }
        var root = 1
        repeat(degree) {
            for (j in result.indices) {
                result[j] = multiply(result[j], root)
                if (j + 1 < result.size) result[j] = result[j] xor result[j + 1]
            }
            root = multiply(root, 0x02)
        }
        return result
    }

    private fun remainder(data: ByteArray, generator: IntArray): ByteArray {
        val result = IntArray(generator.size)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor result[0]
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (i in result.indices) result[i] = result[i] xor multiply(generator[i], factor)
        }
        return ByteArray(result.size) { result[it].toByte() }
    }

    // ---- The matrix. ----

    private class Grid(val size: Int) {
        val dark = Array(size) { BooleanArray(size) }
        val function = Array(size) { BooleanArray(size) }

        fun set(x: Int, y: Int, value: Boolean) {
            dark[y][x] = value
            function[y][x] = true
        }

        fun drawFunctionPatterns(version: Int) {
            for (i in 0 until size) {
                set(6, i, i % 2 == 0)
                set(i, 6, i % 2 == 0)
            }
            finder(3, 3)
            finder(size - 4, 3)
            finder(3, size - 4)
            val positions = ALIGNMENT[version - 1]
            for (i in positions.indices) for (j in positions.indices) {
                // Not over the three finders.
                val corner = (i == 0 && j == 0) || (i == 0 && j == positions.size - 1) || (i == positions.size - 1 && j == 0)
                if (!corner) alignment(positions[i], positions[j])
            }
            // Format areas are reserved now and drawn per mask.
            for (i in 0..8) {
                function[8][i] = true
                function[i][8] = true
            }
            for (i in 0 until 8) {
                function[8][size - 1 - i] = true
                function[size - 1 - i][8] = true
            }
            set(8, size - 8, true)
            if (version >= 7) drawVersion(version)
        }

        private fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val distance = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                set(x, y, distance != 2 && distance != 4)
            }
        }

        private fun alignment(cx: Int, cy: Int) {
            for (dy in -2..2) for (dx in -2..2) set(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
        }

        private fun drawVersion(version: Int) {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = version shl 12 or rem
            for (i in 0 until 18) {
                val bit = bits ushr i and 1 != 0
                val a = size - 11 + i % 3
                val b = i / 3
                set(a, b, bit)
                set(b, a, bit)
            }
        }

        fun drawCodewords(data: ByteArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) for (j in 0..1) {
                    val x = right - j
                    val upward = (right + 1) and 2 == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!function[y][x] && i < data.size * 8) {
                        dark[y][x] = (data[i ushr 3].toInt() ushr (7 - (i and 7))) and 1 != 0
                        i++
                    }
                }
                right -= 2
            }
        }

        fun masked(mask: Int): Array<BooleanArray> = Array(size) { y ->
            BooleanArray(size) { x ->
                val flip = !function[y][x] && when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                dark[y][x] xor flip
            }
        }
    }

    /** Format bits for level M (00) and [mask], in both copies. */
    private fun drawFormat(m: Array<BooleanArray>, size: Int, mask: Int) {
        val data = mask // level M is 00
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = (data shl 10 or rem) xor 0x5412
        fun bit(i: Int) = bits ushr i and 1 != 0
        for (i in 0..5) m[i][8] = bit(i)
        m[7][8] = bit(6)
        m[8][8] = bit(7)
        m[8][7] = bit(8)
        for (i in 9 until 15) m[8][14 - i] = bit(i)
        for (i in 0 until 8) m[8][size - 1 - i] = bit(i)
        for (i in 8 until 15) m[size - 15 + i][8] = bit(i)
        m[size - 8][8] = true
    }

    // ---- Penalty (the four rules of the standard). ----

    private fun penalty(m: Array<BooleanArray>): Int {
        val size = m.size
        var result = 0
        fun line(get: (Int) -> Boolean) {
            var run = 1
            for (i in 1 until size) {
                if (get(i) == get(i - 1)) {
                    run++
                    if (run == 5) result += 3 else if (run > 5) result++
                } else {
                    run = 1
                }
            }
            // Finder-like 1:1:3:1:1 with four light modules on one side.
            for (i in 0..size - 11) {
                val p = BooleanArray(11) { get(i + it) }
                if (FINDER_A.indices.all { p[it] == FINDER_A[it] } || FINDER_B.indices.all { p[it] == FINDER_B[it] }) result += 40
            }
        }
        for (y in 0 until size) line { m[y][it] }
        for (x in 0 until size) line { m[it][x] }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val c = m[y][x]
            if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) result += 3
        }
        val dark = m.sumOf { row -> row.count { it } }
        val total = size * size
        result += ((kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1) * 10
        return result
    }

    private val FINDER_A = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
    private val FINDER_B = FINDER_A.reversedArray()

    private class BitBuffer {
        private val bits = ArrayList<Boolean>()
        val size get() = bits.size

        fun put(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits += value ushr i and 1 != 0
        }

        fun bytes() = ByteArray(bits.size / 8) { b ->
            var v = 0
            for (i in 0 until 8) v = v shl 1 or if (bits[b * 8 + i]) 1 else 0
            v.toByte()
        }
    }
}
