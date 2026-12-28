package com.example.myapplication.agent.runtime.ipc.receipt

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The bounded, non-sensitive projection that may be persisted and returned over Binder.
 *
 * This type deliberately has no prompt, argument, history, payload, or raw response field.
 * [metadata] is a small allowlist of reason/status labels only; it is not an escape hatch for
 * arbitrary response data. The same bytes can therefore be used for a terminal receipt and the
 * corresponding callback without serializing a tool result or user content.
 */
data class IpcReceiptEnvelope(
    val responseCode: String,
    val requestId: String,
    val ok: Boolean? = null,
    val timedOut: Boolean? = null,
    val queueBusy: Boolean? = null,
    val recoveryRequired: Boolean? = null,
    val retryConnection: Boolean? = null,
    val metadata: Map<String, String> = emptyMap(),
)

/** Deterministic, bounded wire codec for [IpcReceiptEnvelope]. */
object IpcReceiptCodec {
    const val MAX_BYTES = 16 * 1024

    private const val MAGIC = "krono-ipc-receipt"
    private const val VERSION = 1
    private const val MAX_METADATA = 8
    private const val MAX_IDENTIFIER_CHARS = 128
    private const val MAX_RESPONSE_CODE_CHARS = 64
    private const val MAX_METADATA_VALUE_CHARS = 256
    private const val FLAG_OK = 1
    private const val FLAG_TIMED_OUT = 1 shl 1
    private const val FLAG_QUEUE_BUSY = 1 shl 2
    private const val FLAG_RECOVERY_REQUIRED = 1 shl 3
    private const val FLAG_RETRY_CONNECTION = 1 shl 4
    private const val KNOWN_FLAGS = FLAG_RETRY_CONNECTION or FLAG_RECOVERY_REQUIRED or
        FLAG_QUEUE_BUSY or FLAG_TIMED_OUT or FLAG_OK

    private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    private val RESPONSE_CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    private val METADATA_KEY = Regex("^[a-z][a-z0-9_]{0,31}$")
    private val METADATA_VALUE = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    private val ALLOWED_METADATA_KEYS = setOf(
        "operation",
        "reason",
        "recovery_reason",
        "status",
        "retry_reason",
    )

    fun encode(envelope: IpcReceiptEnvelope): ByteArray {
        validate(envelope)
        val body = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeUTF(MAGIC)
                output.writeInt(VERSION)
                output.writeUTF(envelope.responseCode)
                output.writeUTF(envelope.requestId)
                output.writeByte(presence(envelope))
                output.writeByte(values(envelope))
                output.writeInt(envelope.metadata.size)
                envelope.metadata.toSortedMap().forEach { (key, value) ->
                    output.writeUTF(key)
                    output.writeUTF(value)
                }
            }
            buffer.toByteArray()
        }
        require(body.size <= MAX_BYTES) { "IPC receipt exceeds $MAX_BYTES bytes" }
        return body
    }

    fun decode(bytes: ByteArray): IpcReceiptEnvelope {
        require(bytes.size <= MAX_BYTES) { "IPC receipt exceeds $MAX_BYTES bytes" }
        require(bytes.isNotEmpty()) { "IPC receipt is empty" }
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readUTF() == MAGIC) { "unsupported IPC receipt magic" }
                require(input.readInt() == VERSION) { "unsupported IPC receipt version" }
                val responseCode = input.readUTF()
                val requestId = input.readUTF()
                require(responseCode.length <= MAX_RESPONSE_CODE_CHARS) { "responseCode is too long" }
                require(requestId.length <= MAX_IDENTIFIER_CHARS) { "requestId is too long" }
                require(RESPONSE_CODE.matches(responseCode)) { "invalid responseCode" }
                require(IDENTIFIER.matches(requestId)) { "invalid requestId" }
                val presence = input.readUnsignedByte()
                val values = input.readUnsignedByte()
                require(presence and KNOWN_FLAGS.inv() == 0) { "unknown receipt presence flags" }
                require(values and KNOWN_FLAGS.inv() == 0) { "unknown receipt value flags" }
                require(values and presence.inv() == 0) { "value set without presence" }
                val metadataCount = input.readInt()
                require(metadataCount in 0..MAX_METADATA) { "invalid receipt metadata count" }
                val metadata = linkedMapOf<String, String>()
                repeat(metadataCount) {
                    val key = input.readUTF()
                    val value = input.readUTF()
                    validateMetadataEntry(key, value)
                    require(metadata.put(key, value) == null) { "duplicate receipt metadata key" }
                }
                require(input.available() == 0) { "trailing IPC receipt bytes" }
                IpcReceiptEnvelope(
                    responseCode = responseCode,
                    requestId = requestId,
                    ok = readFlag(presence, values, FLAG_OK),
                    timedOut = readFlag(presence, values, FLAG_TIMED_OUT),
                    queueBusy = readFlag(presence, values, FLAG_QUEUE_BUSY),
                    recoveryRequired = readFlag(presence, values, FLAG_RECOVERY_REQUIRED),
                    retryConnection = readFlag(presence, values, FLAG_RETRY_CONNECTION),
                    metadata = metadata.toSortedMap(),
                )
            }
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (failure: Exception) {
            throw IllegalArgumentException("invalid IPC receipt", failure)
        }
    }

    private fun validate(envelope: IpcReceiptEnvelope) {
        require(RESPONSE_CODE.matches(envelope.responseCode)) { "responseCode must be bounded" }
        require(IDENTIFIER.matches(envelope.requestId)) { "requestId must be bounded" }
        require(envelope.responseCode.length <= MAX_RESPONSE_CODE_CHARS)
        require(envelope.requestId.length <= MAX_IDENTIFIER_CHARS)
        require(envelope.metadata.size <= MAX_METADATA) { "too many receipt metadata entries" }
        envelope.metadata.forEach { (key, value) -> validateMetadataEntry(key, value) }
    }

    private fun validateMetadataEntry(key: String, value: String) {
        require(key in ALLOWED_METADATA_KEYS && METADATA_KEY.matches(key)) {
            "metadata key is not allowlisted"
        }
        require(value.length <= MAX_METADATA_VALUE_CHARS && METADATA_VALUE.matches(value)) {
            "receipt metadata value must be a bounded code"
        }
    }

    private fun presence(envelope: IpcReceiptEnvelope): Int =
        flag(envelope.ok, FLAG_OK) or
            flag(envelope.timedOut, FLAG_TIMED_OUT) or
            flag(envelope.queueBusy, FLAG_QUEUE_BUSY) or
            flag(envelope.recoveryRequired, FLAG_RECOVERY_REQUIRED) or
            flag(envelope.retryConnection, FLAG_RETRY_CONNECTION)

    private fun values(envelope: IpcReceiptEnvelope): Int =
        value(envelope.ok, FLAG_OK) or
            value(envelope.timedOut, FLAG_TIMED_OUT) or
            value(envelope.queueBusy, FLAG_QUEUE_BUSY) or
            value(envelope.recoveryRequired, FLAG_RECOVERY_REQUIRED) or
            value(envelope.retryConnection, FLAG_RETRY_CONNECTION)

    private fun flag(value: Boolean?, bit: Int): Int = if (value == null) 0 else bit
    private fun value(value: Boolean?, bit: Int): Int = if (value == true) bit else 0

    private fun readFlag(presence: Int, values: Int, bit: Int): Boolean? = when {
        presence and bit == 0 -> null
        values and bit != 0 -> true
        else -> false
    }
}
