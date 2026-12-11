package com.jigin.tvremote.phone.atv

import java.io.ByteArrayOutputStream

/** Encoders/decoders for RemoteMessage (port 6466). */
object RemoteMessages {
    const val FEATURES = 611 // PING|KEY|POWER|VOLUME|APP_LINK

    const val DIR_START_LONG = 1
    const val DIR_END_LONG = 2
    const val DIR_SHORT = 3

    const val KEY_HOME = 3
    const val KEY_BACK = 4
    const val KEY_DPAD_UP = 19
    const val KEY_DPAD_DOWN = 20
    const val KEY_DPAD_LEFT = 21
    const val KEY_DPAD_RIGHT = 22
    const val KEY_DPAD_CENTER = 23
    const val KEY_VOLUME_UP = 24
    const val KEY_VOLUME_DOWN = 25
    const val KEY_POWER = 26
    const val KEY_MEDIA_PLAY_PAUSE = 85
    const val KEY_VOLUME_MUTE = 164
    const val KEY_APP_SWITCH = 187

    sealed class Inbound {
        data class Configure(val code1: Int) : Inbound()
        data class SetActive(val active: Int) : Inbound()
        data class Error(val value: Boolean) : Inbound()
        data class PingRequest(val val1: Int) : Inbound()
        data class Start(val started: Boolean) : Inbound()
        data class Other(val field: Int) : Inbound()
    }

    fun decode(data: ByteArray): List<Inbound> {
        val r = ProtoWire.Reader(data)
        val out = mutableListOf<Inbound>()
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            val field = r.fieldNumber(tag)
            val wire = r.wireType(tag)
            if (wire != ProtoWire.WIRE_LEN) {
                r.skipField(wire)
                continue
            }
            val body = r.readBytes()
            when (field) {
                1 -> out += Inbound.Configure(parseConfigureCode1(body))
                2 -> out += Inbound.SetActive(parseActive(body))
                3 -> out += Inbound.Error(parseErrorValue(body))
                8 -> out += Inbound.PingRequest(parsePingVal1(body))
                40 -> out += Inbound.Start(parseStarted(body))
                else -> out += Inbound.Other(field)
            }
        }
        return out
    }

    fun configure(code1: Int, model: String, vendor: String): ByteArray {
        val deviceInfo = ByteArrayOutputStream().also {
            ProtoWire.writeStringField(it, 1, model)
            ProtoWire.writeStringField(it, 2, vendor)
            ProtoWire.writeVarintField(it, 3, 1)
            ProtoWire.writeStringField(it, 4, "1")
            ProtoWire.writeStringField(it, 5, "atvremote")
            ProtoWire.writeStringField(it, 6, "1.0.0")
        }.toByteArray()
        val configure = ByteArrayOutputStream().also {
            ProtoWire.writeVarintField(it, 1, code1.toLong())
            ProtoWire.writeMessageField(it, 2, deviceInfo)
        }.toByteArray()
        return ByteArrayOutputStream().also {
            ProtoWire.writeMessageField(it, 1, configure)
        }.toByteArray()
    }

    fun setActive(active: Int): ByteArray {
        val body = ByteArrayOutputStream().also {
            ProtoWire.writeVarintField(it, 1, active.toLong())
        }.toByteArray()
        return ByteArrayOutputStream().also {
            ProtoWire.writeMessageField(it, 2, body)
        }.toByteArray()
    }

    fun pingResponse(val1: Int): ByteArray {
        val body = ByteArrayOutputStream().also {
            ProtoWire.writeVarintField(it, 1, val1.toLong())
        }.toByteArray()
        return ByteArrayOutputStream().also {
            ProtoWire.writeMessageField(it, 9, body)
        }.toByteArray()
    }

    fun keyInject(keyCode: Int, direction: Int): ByteArray {
        val body = ByteArrayOutputStream().also {
            ProtoWire.writeVarintField(it, 1, keyCode.toLong())
            ProtoWire.writeVarintField(it, 2, direction.toLong())
        }.toByteArray()
        return ByteArrayOutputStream().also {
            ProtoWire.writeMessageField(it, 10, body)
        }.toByteArray()
    }

    private fun parseConfigureCode1(data: ByteArray): Int {
        val r = ProtoWire.Reader(data)
        var code1 = FEATURES
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            when (r.fieldNumber(tag)) {
                1 -> code1 = r.readVarint().toInt()
                else -> r.skipField(r.wireType(tag))
            }
        }
        return code1
    }

    private fun parseActive(data: ByteArray): Int {
        val r = ProtoWire.Reader(data)
        var active = FEATURES
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            when (r.fieldNumber(tag)) {
                1 -> active = r.readVarint().toInt()
                else -> r.skipField(r.wireType(tag))
            }
        }
        return active
    }

    private fun parsePingVal1(data: ByteArray): Int {
        val r = ProtoWire.Reader(data)
        var v = 0
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            when (r.fieldNumber(tag)) {
                1 -> v = r.readVarint().toInt()
                else -> r.skipField(r.wireType(tag))
            }
        }
        return v
    }

    private fun parseStarted(data: ByteArray): Boolean {
        val r = ProtoWire.Reader(data)
        var started = false
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            when (r.fieldNumber(tag)) {
                1 -> started = r.readVarint() != 0L
                else -> r.skipField(r.wireType(tag))
            }
        }
        return started
    }

    private fun parseErrorValue(data: ByteArray): Boolean {
        val r = ProtoWire.Reader(data)
        var value = false
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            when (r.fieldNumber(tag)) {
                1 -> value = r.readVarint() != 0L
                else -> r.skipField(r.wireType(tag))
            }
        }
        return value
    }
}
