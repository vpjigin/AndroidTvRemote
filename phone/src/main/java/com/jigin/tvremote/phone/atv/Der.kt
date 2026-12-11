package com.jigin.tvremote.phone.atv

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.Calendar
import java.util.TimeZone

/** Minimal DER encoder for a self-signed X.509 v3 certificate. */
object Der {
    fun length(len: Int): ByteArray {
        require(len >= 0)
        return when {
            len < 0x80 -> byteArrayOf(len.toByte())
            len <= 0xFF -> byteArrayOf(0x81.toByte(), len.toByte())
            len <= 0xFFFF -> byteArrayOf(
                0x82.toByte(),
                (len ushr 8).toByte(),
                (len and 0xFF).toByte()
            )
            else -> byteArrayOf(
                0x83.toByte(),
                (len ushr 16).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
        }
    }

    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val len = length(content.size)
        return ByteArray(1 + len.size + content.size).also { out ->
            out[0] = tag.toByte()
            System.arraycopy(len, 0, out, 1, len.size)
            System.arraycopy(content, 0, out, 1 + len.size, content.size)
        }
    }

    fun sequence(vararg parts: ByteArray): ByteArray =
        tlv(0x30, concat(*parts))

    fun set(vararg parts: ByteArray): ByteArray =
        tlv(0x31, concat(*parts))

    /** Context-specific [n] EXPLICIT. */
    fun contextExplicit(n: Int, content: ByteArray): ByteArray =
        tlv(0xA0 or (n and 0x1F), content)

    fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)

    fun integer(value: BigInteger): ByteArray {
        var bytes = value.toByteArray() // big-endian two's complement
        // DER: if high bit set on positive number, prepend 0x00 (toByteArray already does for BigInteger)
        // For explicit positive encoding of raw bytes:
        if (value.signum() >= 0 && bytes.isNotEmpty() && (bytes[0].toInt() and 0x80) != 0) {
            bytes = byteArrayOf(0x00) + bytes
        }
        return tlv(0x02, bytes)
    }

    fun integer(value: Long): ByteArray = integer(BigInteger.valueOf(value))

    fun oid(dots: String): ByteArray {
        val parts = dots.split('.').map { it.toLong() }
        require(parts.size >= 2)
        val body = ByteArrayOutputStream()
        body.write((40 * parts[0] + parts[1]).toInt())
        for (i in 2 until parts.size) {
            writeBase128(body, parts[i])
        }
        return tlv(0x06, body.toByteArray())
    }

    fun utf8String(value: String): ByteArray =
        tlv(0x0C, value.toByteArray(Charsets.UTF_8))

    fun bitString(unusedBits: Int, payload: ByteArray): ByteArray {
        require(unusedBits in 0..7)
        return tlv(0x03, byteArrayOf(unusedBits.toByte()) + payload)
    }

    fun utcTime(cal: Calendar): ByteArray {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = cal.timeInMillis }
        val yy = c.get(Calendar.YEAR) % 100
        val s = "%02d%02d%02d%02d%02d%02dZ".format(
            yy,
            c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH),
            c.get(Calendar.HOUR_OF_DAY),
            c.get(Calendar.MINUTE),
            c.get(Calendar.SECOND)
        )
        return tlv(0x17, s.toByteArray(Charsets.US_ASCII))
    }

    fun generalizedTime(cal: Calendar): ByteArray {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = cal.timeInMillis }
        val s = "%04d%02d%02d%02d%02d%02dZ".format(
            c.get(Calendar.YEAR),
            c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH),
            c.get(Calendar.HOUR_OF_DAY),
            c.get(Calendar.MINUTE),
            c.get(Calendar.SECOND)
        )
        return tlv(0x18, s.toByteArray(Charsets.US_ASCII))
    }

    fun time(cal: Calendar): ByteArray {
        val year = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = cal.timeInMillis
        }.get(Calendar.YEAR)
        return if (year >= 2050) generalizedTime(cal) else utcTime(cal)
    }

    /** AlgorithmIdentifier for sha256WithRSAEncryption. */
    fun sha256WithRsaEncryption(): ByteArray =
        sequence(oid("1.2.840.113549.1.1.11"), nullValue())

    /** Name with a single CN RDN as UTF8String. */
    fun nameCn(cn: String): ByteArray {
        val atv = sequence(oid("2.5.4.3"), utf8String(cn))
        val rdn = set(atv)
        return sequence(rdn)
    }

    fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    private fun writeBase128(out: ByteArrayOutputStream, value: Long) {
        var v = value
        require(v >= 0)
        val stack = ArrayList<Int>()
        stack.add((v and 0x7F).toInt())
        v = v ushr 7
        while (v > 0) {
            stack.add(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        for (i in stack.size - 1 downTo 0) out.write(stack[i])
    }
}
