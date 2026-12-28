package com.example.myapplication.agent

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * Deterministically identifies one logical tool call without serializing its source fields.
 *
 * [turnOrdinal] is one-based and [callOrdinal] is zero-based within that model turn.
 * The argument value itself must not be supplied: callers provide only its SHA-256 digest.
 * Length-prefixed UTF-8 fields and a versioned domain tag keep the encoding unambiguous.
 * This is a correlation hash, not encryption; low-entropy source values may still be guessed
 * offline. Callers must keep raw arguments out of the identity and the durable journal.
 */
object DurableInvocationIdentity {
    private const val DOMAIN = "KRONO:durable-tool-invocation:v1"
    private const val PREFIX = "inv1_"

    private val opaqueId = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    private val providerCallIdPattern = Regex("^[A-Za-z0-9_.:-]{1,256}$")
    private val toolNamePattern = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,127}$")
    private val sha256Pattern = Regex("^[a-f0-9]{64}$")
    private const val HEX = "0123456789abcdef"

    /** Returns a stable, privacy-minimal ID suitable for the durable invocation journal. */
    fun create(
        runId: String,
        turnOrdinal: Int,
        callOrdinal: Int,
        providerCallId: String? = null,
        toolName: String,
        argumentDigest: String,
    ): String {
        require(opaqueId.matches(runId)) { "runId must be a bounded opaque identifier" }
        require(turnOrdinal >= 1) { "turnOrdinal must be one-based and positive" }
        require(callOrdinal >= 0) { "callOrdinal must be zero-based and non-negative" }
        require(providerCallId == null || providerCallIdPattern.matches(providerCallId)) {
            "providerCallId must be a bounded opaque identifier when present"
        }
        require(toolNamePattern.matches(toolName)) { "toolName is invalid" }
        require(sha256Pattern.matches(argumentDigest)) { "argumentDigest must be SHA-256 hex" }

        val canonical = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeText(DOMAIN)
                output.writeText(runId)
                output.writeInt(turnOrdinal)
                output.writeInt(callOrdinal)
                output.writeBoolean(providerCallId != null)
                if (providerCallId != null) output.writeText(providerCallId)
                output.writeText(toolName)
                output.writeText(argumentDigest)
            }
        }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical)
        return PREFIX + digest.toLowerHex()
    }

    private fun DataOutputStream.writeText(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        writeInt(encoded.size)
        write(encoded)
    }

    private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
        for (byte in this@toLowerHex) {
            val value = byte.toInt() and 0xff
            append(HEX[value ushr 4])
            append(HEX[value and 0x0f])
        }
    }
}
