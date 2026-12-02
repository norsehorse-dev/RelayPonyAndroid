package com.relaypony.session.wan

/**
 * A localization-agnostic status emitted by [WanTransfer]. The session module has no access to the
 * app's string resources, so it reports a [kind] (plus any argument), and the app layer maps it to a
 * localized, in-app-language string. This keeps every user-facing translation in the app's
 * strings.xml and out of this pure-logic module.
 */
enum class WanStatusKind {
    READY,
    IN_PROGRESS,
    ADD_FILES,
    PREPARING,
    PREPARE_FAILED,
    CONNECTING,
    SENDING,
    SENDING_RELAY,
    SENT,
    SEND_FAILED,
    RECEIVING,
    RECEIVING_RELAY,
    RECEIVED,
    RECEIVE_FAILED,
    /** The user stopped the send. */
    CANCELLED,
    /** 5.0: the post-quantum key exchange with this device hasn't finished; try again shortly. */
    PQ_PENDING,
    /** 5.0: this device requires post-quantum and the other one isn't on RelayPony 5 yet. */
    PQ_REQUIRED,
    /** 5.0: no relay inbox is on record for this device; pairing again fixes it. */
    NO_ROUTE,
    /** 5.0: this device's relay server has no mailboxes (a 1.x relay) and needs updating. */
    RELAY_OUTDATED,
}

/**
 * @param arg   an optional string argument (an error message, or the sender's name for RECEIVED).
 * @param count an optional numeric argument (the received file count for RECEIVED).
 */
data class WanStatus(
    val kind: WanStatusKind,
    val arg: String? = null,
    val count: Int = 0,
)
