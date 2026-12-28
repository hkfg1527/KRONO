package com.example.myapplication.agent.runtime.ipc.receipt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IpcReceiptCodecTest {
    @Test
    fun roundTripIsStableAndContainsOnlyAllowlistedReceiptFields() {
        val receipt = IpcReceiptEnvelope(
            responseCode = "RECOVERY_REQUIRED",
            requestId = "request-7",
            ok = false,
            timedOut = null,
            queueBusy = false,
            recoveryRequired = true,
            retryConnection = true,
            metadata = mapOf(
                "reason" to "owner_mismatch",
                "recovery_reason" to "owner_mismatch",
                "status" to "recovery",
            ),
        )

        val encoded = IpcReceiptCodec.encode(receipt)
        assertArrayEquals(encoded, IpcReceiptCodec.encode(receipt))
        assertEquals(receipt, IpcReceiptCodec.decode(encoded))
    }

    @Test
    fun rejectsPromptArgumentsCredentialsHistoryPayloadAndRawResponseFields() {
        listOf("prompt", "arguments", "credentials", "history", "payload", "raw_response").forEach { key ->
            assertThrows(IllegalArgumentException::class.java) {
                IpcReceiptCodec.encode(
                    IpcReceiptEnvelope(
                        responseCode = "OK",
                        requestId = "request-1",
                        metadata = mapOf(key to "blocked"),
                    ),
                )
            }
        }
    }

    @Test
    fun rejectsUnknownMetadataAndMalformedIdentity() {
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.encode(
                IpcReceiptEnvelope("OK", "request-1", metadata = mapOf("arbitrary" to "value")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.encode(IpcReceiptEnvelope("bad code!", "request-1"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.encode(
                IpcReceiptEnvelope("OK", "request-1", metadata = mapOf("reason" to "contains spaces")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.encode(IpcReceiptEnvelope("OK", "request with spaces"))
        }
    }

    @Test
    fun enforcesBoundedSizeAndRejectsTrailingOrUnknownWireData() {
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.decode(ByteArray(IpcReceiptCodec.MAX_BYTES + 1))
        }

        val encoded = IpcReceiptCodec.encode(
            IpcReceiptEnvelope("OK", "request-1", metadata = mapOf("status" to "done")),
        )
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.decode(encoded + byteArrayOf(0x01))
        }
        assertThrows(IllegalArgumentException::class.java) {
            IpcReceiptCodec.decode(encoded.copyOf().also { it[0] = 'x'.code.toByte() })
        }
    }
}
