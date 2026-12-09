package com.clawmate.platform.codex

/** Bytes sealed to one durable receipt, including the name sent in its upload. */
interface CodexReservedAttachment {
    val name: String
    val size: Int
    val image: Boolean
    fun verifiedBytes(): ByteArray
}
