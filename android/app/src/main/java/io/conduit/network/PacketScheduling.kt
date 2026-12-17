package io.conduit.network

import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType

internal enum class PacketPriority { CRITICAL, INTERACTIVE, NORMAL, BULK }

internal object PacketScheduling {
    const val MAX_OUTGOING_FRAME = 1024 * 1024
    const val HANDSHAKE_FRAME_LIMIT = 64 * 1024

    fun priority(type: String, bytes: Int) = when (type) {
        PacketType.PING, PacketType.PONG, PacketType.DISCONNECT, PacketType.UNPAIR,
        PacketType.PAIR_REQUEST, PacketType.PAIR_COMMIT, PacketType.PAIR_NONCE, PacketType.PAIR_RESPONSE,
        PacketType.PAIR_FINALIZE, PacketType.PAIR_CANCEL, ConnectionPolicy.SELECTION_PACKET -> PacketPriority.CRITICAL
        PacketType.INPUT, PacketType.PC_INPUT, PacketType.MEDIA_COMMAND, PacketType.REMOTE_COMMAND,
        PacketType.NOTIFICATION_ACTION, PacketType.SMS_SEND, PacketType.OPEN_LINK,
        PacketType.WEBCAM_START, PacketType.WEBCAM_STOP, PacketType.WEBCAM_SWITCH,
        PacketType.SCREEN_START, PacketType.SCREEN_STOP, PacketType.DESKTOP_START, PacketType.DESKTOP_STOP,
        PacketType.FILE_SEARCH, PacketType.FILE_SEARCH_CANCEL, PacketType.DIR_LIST, PacketType.FILE_REQUEST ->
            PacketPriority.INTERACTIVE
        PacketType.FILE_OFFER, PacketType.FILE_CHUNK, PacketType.FILE_COMPLETE, PacketType.FILE_CANCEL,
        PacketType.FILE_SEARCH_RESULT, PacketType.DIR_LIST_RESULT, PacketType.SMS_LIST -> PacketPriority.BULK
        PacketType.BATTERY, PacketType.DEVICE_STATUS, PacketType.MEDIA_STATE,
        PacketType.CLIPBOARD, PacketType.NOTIFICATION, PacketType.FILE_ACCEPT, PacketType.FILE_RESULT -> PacketPriority.NORMAL
        else -> if (bytes >= 32 * 1024) PacketPriority.BULK else PacketPriority.NORMAL
    }

    fun replaceableKey(packet: Packet): String? = when (packet.type) {
        PacketType.BATTERY, PacketType.DEVICE_STATUS, PacketType.MEDIA_STATE -> packet.type
        PacketType.PC_INPUT -> "moveabs".takeIf { packet.body.opt("action") == it }
        else -> null
    }
}
