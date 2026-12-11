package com.jigin.tvremote.phone.atv

import java.io.ByteArrayOutputStream

/** Encoders/decoders for polo OuterMessage (pairing on port 6467). */
object PoloMessages {
    const val STATUS_OK = 200
    const val ENCODING_HEX = 3
    const val ROLE_INPUT = 1

    data class Outer(
        val protocolVersion: Int = 2,
        val status: Int = STATUS_OK,
        val pairingRequestAck: Boolean = false,
        val options: Boolean = false,
        val configurationAck: Boolean = false,
        val secretAck: Boolean = false,
        val which: Int = 0, // field number of payload if known
    )

    fun encodeOuter(
        pairingRequest: ByteArray? = null,
        options: ByteArray? = null,
        configuration: ByteArray? = null,
        secret: ByteArray? = null,
        status: Int = STATUS_OK,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ProtoWire.writeVarintField(out, 1, 2) // protocol_version
        ProtoWire.writeVarintField(out, 2, status.toLong())
        when {
            pairingRequest != null -> ProtoWire.writeMessageField(out, 10, pairingRequest)
            options != null -> ProtoWire.writeMessageField(out, 20, options)
            configuration != null -> ProtoWire.writeMessageField(out, 30, configuration)
            secret != null -> ProtoWire.writeMessageField(out, 40, secret)
        }
        return out.toByteArray()
    }

    fun pairingRequest(serviceName: String, clientName: String): ByteArray {
        val out = ByteArrayOutputStream()
        ProtoWire.writeStringField(out, 1, serviceName)
        ProtoWire.writeStringField(out, 2, clientName)
        return out.toByteArray()
    }

    fun optionsHexInput(): ByteArray {
        val encoding = ByteArrayOutputStream().also {
            ProtoWire.writeVarintField(it, 1, ENCODING_HEX.toLong())
            ProtoWire.writeVarintField(it, 2, 6)
        }.toByteArray()
        val out = ByteArrayOutputStream()
        ProtoWire.writeMessageField(out, 1, encoding) // input_encodings
        ProtoWire.writeVarintField(out, 3, ROLE_INPUT.toLong()) // preferred_role
        return out.toByteArray()
    }

    fun configurationHexInput(): ByteArray {
        val encoding = ByteArrayOutputStream().also {
            ProtoWire.writeVarintField(it, 1, ENCODING_HEX.toLong())
            ProtoWire.writeVarintField(it, 2, 6)
        }.toByteArray()
        val out = ByteArrayOutputStream()
        ProtoWire.writeMessageField(out, 1, encoding)
        ProtoWire.writeVarintField(out, 2, ROLE_INPUT.toLong())
        return out.toByteArray()
    }

    fun secret(hash: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ProtoWire.writeBytesField(out, 1, hash)
        return out.toByteArray()
    }

    fun decodeOuter(data: ByteArray): Outer {
        val r = ProtoWire.Reader(data)
        var version = 2
        var status = STATUS_OK
        var which = 0
        var pairingRequestAck = false
        var options = false
        var configurationAck = false
        var secretAck = false
        while (r.hasMore()) {
            val tag = r.nextTag() ?: break
            val field = r.fieldNumber(tag)
            val wire = r.wireType(tag)
            when (field) {
                1 -> version = r.readVarint().toInt()
                2 -> status = r.readVarint().toInt()
                11 -> {
                    which = 11
                    pairingRequestAck = true
                    if (wire == ProtoWire.WIRE_LEN) r.readBytes() else r.skipField(wire)
                }
                20 -> {
                    which = 20
                    options = true
                    if (wire == ProtoWire.WIRE_LEN) r.readBytes() else r.skipField(wire)
                }
                31 -> {
                    which = 31
                    configurationAck = true
                    if (wire == ProtoWire.WIRE_LEN) r.readBytes() else r.skipField(wire)
                }
                41 -> {
                    which = 41
                    secretAck = true
                    if (wire == ProtoWire.WIRE_LEN) r.readBytes() else r.skipField(wire)
                }
                else -> r.skipField(wire)
            }
        }
        return Outer(
            protocolVersion = version,
            status = status,
            pairingRequestAck = pairingRequestAck,
            options = options,
            configurationAck = configurationAck,
            secretAck = secretAck,
            which = which,
        )
    }
}
