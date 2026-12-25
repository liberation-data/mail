package org.liberationdata.mail.store

import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A Windows icon file (.ico), as websites have: one picture in several sizes, each a PNG or a bitmap without its file
 * header. Java reads none; this reads the largest, for [Thumbnailer.icon] alone. Its list of what it holds isn't
 * believed: a PNG goes by its own size, and a bitmap is at most [MOST] px a side by its own header too.
 */
internal object IconFile {
    /** px a side: the format's own limit. */
    private const val MOST = 256
    private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

    class Entry(val width: Int, val bits: Int, val bytes: ByteArray) {
        val isPng: Boolean get() = bytes.size > PNG.size && PNG.indices.all { bytes[it] == PNG[it] }
    }

    fun isOne(b: ByteArray): Boolean = b.size > 22 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 1 && b[3].toInt() == 0

    /** The largest picture it says it holds, of those that are in the file; of two as large, the one of more colours. */
    fun largest(b: ByteArray): Entry? {
        val file = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val n = file.getShort(4).toInt() and 0xffff
        return (0 until n).asSequence().map { 6 + 16 * it }.takeWhile { it + 16 <= b.size }.mapNotNull { at ->
            val (size, from) = file.getInt(at + 8) to file.getInt(at + 12)
            if (size <= 0 || from < 0 || size > b.size - from) null
            else Triple(at, from, size)
        }.maxWithOrNull(compareBy({ (at) -> width(b[at]) }, { (at) -> file.getShort(at + 6).toInt() }))
            ?.let { (at, from, size) -> Entry(width(b[at]), file.getShort(at + 6).toInt(), b.copyOfRange(from, from + size)) }
    }

    private fun width(b: Byte): Int = (b.toInt() and 0xff).let { if (it == 0) MOST else it }

    /**
     * The bitmap in [b]: 1, 4, 8, 24 or 32 bits a dot, not compressed, its rows from the bottom up, then a bit a dot for
     * which are clear. That is the transparency of all but 32 bits, which have their own (unless they leave it all 0).
     * Null for any other; what ends too soon throws.
     */
    fun bitmap(b: ByteArray): BufferedImage? {
        val d = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val head = d.getInt(0)
        val w = d.getInt(4)
        // Both pictures' height: the colours', and the clear dots'.
        val h = d.getInt(8) / 2
        val bits = d.getShort(14).toInt()
        if (head !in 40..124 || w !in 1..MOST || h !in 1..MOST || bits !in setOf(1, 4, 8, 24, 32) || d.getInt(16) != 0) return null
        val colours = if (bits > 8) 0 else d.getInt(32).takeIf { it in 1..(1 shl bits) } ?: (1 shl bits)
        val dots = head + 4 * colours
        val row = (w * bits + 31) / 32 * 4
        val clear = dots + row * h
        val clearRow = (w + 31) / 32 * 4
        val masked = clear + clearRow * h <= b.size
        fun byte(at: Int) = b[at].toInt() and 0xff
        fun bit(at: Int, x: Int) = byte(at + x / 8) shr (7 - x % 8) and 1
        val argb = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val from = dots + row * (h - 1 - y)
            argb[y * w + x] = when (bits) {
                32 -> d.getInt(from + 4 * x)
                24 -> byte(from + 3 * x) or (byte(from + 3 * x + 1) shl 8) or (byte(from + 3 * x + 2) shl 16)
                else -> {
                    val n = byte(from + x * bits / 8) shr (8 - bits - x * bits % 8) and ((1 shl bits) - 1)
                    if (n < colours) d.getInt(head + 4 * n) and 0xffffff else 0
                }
            }
        }
        if (bits != 32 || argb.all { it ushr 24 == 0 }) for (y in 0 until h) for (x in 0 until w) {
            val seen = !masked || bit(clear + clearRow * (h - 1 - y), x) == 0
            argb[y * w + x] = argb[y * w + x] and 0xffffff or (if (seen) 0xff shl 24 else 0)
        }
        return BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, w, h, argb, 0, w) }
    }
}
