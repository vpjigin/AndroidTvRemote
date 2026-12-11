package com.jigin.tvremote.phone.atv

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/** Minimal protobuf wire codec (varint + length-delimited) for ATV Remote. */
object ProtoWire {
    const val WIRE_VARINT = 0
    const val WIRE_LEN = 2

    fun encodeVarint(value: Long): ByteArray {
        var v = value
        val out = ByteArrayOutputStream(10)
        while (true) {
            if (v and 0x7FL.inv() == 0L) {
                out.write(v.toInt())
                break
            }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        return out.toByteArray()
    }

    fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        out.write(encodeVarint(value))
    }

    fun writeTag(out: ByteArrayOutputStream, field: Int, wireType: Int) {
        writeVarint(out, ((field.toLong() shl 3) or wireType.toLong()))
    }

    fun writeVarintField(out: ByteArrayOutputStream, field: Int, value: Long) {
        writeTag(out, field, WIRE_VARINT)
        writeVarint(out, value)
    }

    fun writeBoolField(out: ByteArrayOutputStream, field: Int, value: Boolean) {
        writeVarintField(out, field, if (value) 1 else 0)
    }

    fun writeBytesField(out: ByteArrayOutputStream, field: Int, data: ByteArray) {
        writeTag(out, field, WIRE_LEN)
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    fun writeStringField(out: ByteArrayOutputStream, field: Int, value: String) {
        writeBytesField(out, field, value.toByteArray(StandardCharsets.UTF_8))
    }

    fun writeMessageField(out: ByteArrayOutputStream, field: Int, message: ByteArray) {
        writeBytesField(out, field, message)
    }

    fun writeFrame(stream: OutputStream, message: ByteArray) {
        stream.write(encodeVarint(message.size.toLong()))
        stream.write(message)
        stream.flush()
    }

    fun readVarintFromStream(inp: InputStream): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val b = inp.read()
            if (b < 0) throw EOFException("EOF reading varint")
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
            if (shift > 63) throw IllegalStateException("varint too long")
        }
    }

    fun readFrame(inp: InputStream): ByteArray {
        val len = readVarintFromStream(inp).toInt()
        if (len < 0 || len > 1_000_000) throw IllegalStateException("bad frame length $len")
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(buf, off, len - off)
            if (n < 0) throw EOFException("EOF reading frame body")
            off += n
        }
        return buf
    }

    class Reader(private val data: ByteArray) {
        private var pos = 0

        fun hasMore(): Boolean = pos < data.size

        fun nextTag(): Int? {
            if (!hasMore()) return null
            val tag = readVarint().toInt()
            return tag
        }

        fun fieldNumber(tag: Int): Int = tag ushr 3
        fun wireType(tag: Int): Int = tag and 0x7

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= data.size) throw EOFException("EOF in message")
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw IllegalStateException("varint too long")
            }
        }

        fun readBytes(): ByteArray {
            val len = readVarint().toInt()
            if (len < 0 || pos + len > data.size) throw EOFException("bad length-delimited")
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        fun readString(): String = String(readBytes(), StandardCharsets.UTF_8)

        fun skipField(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint()
                WIRE_LEN -> readBytes()
                1 -> pos += 8 // 64-bit
                5 -> pos += 4 // 32-bit
                else -> throw IllegalStateException("unsupported wire type $wireType")
            }
        }
    }
}
