package com.shuangqiao.ancsdetector.history

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

object HistorySerializer {
    const val VERSION: Byte = 2

    private val MAGIC = byteArrayOf('S'.code.toByte(), 'Q'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte())
    private const val MAX_RECORDS = HistoryStore.MAX_RECORDS
    private const val MAX_FIELD_BYTES = 1_048_576

    fun encode(records: List<HistoryRecord>): ByteArray {
        require(records.size <= MAX_RECORDS) { "Too many history records: ${records.size}" }
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.write(MAGIC)
                output.writeByte(VERSION.toInt())
                output.writeInt(records.size)
                records.forEach { record ->
                    output.writeString(record.id)
                    output.writeString(record.appIdentifier)
                    output.writeString(record.source)
                    output.writeString(record.title)
                    output.writeString(record.body)
                    output.writeNullableString(record.otp)
                    output.writeLong(record.timestampMillis)
                    output.writeByte(record.kind.ordinal)
                    output.writeBoolean(record.pinned)
                }
            }
            bytes.toByteArray()
        }
    }

    fun decode(bytes: ByteArray): List<HistoryRecord> = runCatching {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = ByteArray(MAGIC.size)
            input.readFully(magic)
            require(magic.contentEquals(MAGIC)) { "Wrong history magic" }
            val version = input.readByte()
            require(version == 1.toByte() || version == 2.toByte()) { "Unsupported history version" }

            val count = input.readInt()
            require(count in 0..MAX_RECORDS) { "Invalid history count: $count" }
            List(count) {
                val id = input.readString()
                val appIdentifier = input.readString()
                val source = input.readString()
                val title = input.readString()
                val body = input.readString()
                val otp = input.readNullableString()
                val timestampMillis = input.readLong()
                val kind = when (input.readUnsignedByte()) {
                    HistoryKind.OTP.ordinal -> HistoryKind.OTP
                    HistoryKind.MESSAGE.ordinal -> HistoryKind.MESSAGE
                    else -> HistoryKind.MESSAGE
                }
                // v1 history (written by older builds) has no pinned flag; default to false.
                val pinned = if (version >= 2) input.readBoolean() else false
                HistoryRecord(
                    id = id,
                    appIdentifier = appIdentifier,
                    source = source,
                    title = title,
                    body = body,
                    otp = otp,
                    timestampMillis = timestampMillis,
                    kind = kind,
                    pinned = pinned,
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun DataOutputStream.writeString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        require(encoded.size <= MAX_FIELD_BYTES) { "History field is too large" }
        writeInt(encoded.size)
        write(encoded)
    }

    private fun DataOutputStream.writeNullableString(value: String?) {
        if (value == null) {
            writeInt(-1)
        } else {
            writeString(value)
        }
    }

    private fun DataInputStream.readString(): String {
        val length = readInt()
        require(length in 0..MAX_FIELD_BYTES) { "Invalid history field length: $length" }
        val encoded = ByteArray(length)
        readFully(encoded)
        return encoded.toString(Charsets.UTF_8)
    }

    private fun DataInputStream.readNullableString(): String? {
        val length = readInt()
        if (length == -1) return null
        require(length in 0..MAX_FIELD_BYTES) { "Invalid nullable history field length: $length" }
        val encoded = ByteArray(length)
        readFully(encoded)
        return encoded.toString(Charsets.UTF_8)
    }
}
