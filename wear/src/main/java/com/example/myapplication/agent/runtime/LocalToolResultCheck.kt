package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolTurnReceipts

/** Historical signal only: an absence of recorded receipts proves nothing. */
internal fun localToolResultCheck(history: List<ChatMessage>): Int {
    var unconfirmed = 0
    for (i in (history.size - 1) downTo (history.size - 128).coerceAtLeast(0)) {
        if (ToolTurnReceipts.isUnconfirmed(history[i])) unconfirmed++
    }
    return unconfirmed
}
