package com.example.core

import java.security.SecureRandom
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

const val DHOOTA_SERVICE_ID = "org.dhoota.sos"
const val PROTOCOL_VERSION = 1
const val SECURITY_PROTOCOL_VERSION = 2
const val MAX_RELAY_HOPS = 3
const val MAX_WIRE_MESSAGE_BYTES = 16_384
const val MAX_IDENTIFIER_LENGTH = 128
const val MAX_DISPLAY_NAME_LENGTH = 80
const val MAX_FUTURE_CLOCK_SKEW_MS = 5L * 60_000L
const val DEFAULT_MESSAGE_TTL_MS = 24L * 60L * 60_000L
const val EXTRA_FROM_NOTIFICATION = "org.dhoota.sos.EXTRA_FROM_NOTIFICATION"
const val EXTRA_ALERT_SOS_ID = "org.dhoota.sos.EXTRA_ALERT_SOS_ID"
const val EXTRA_START_SOS_COUNTDOWN = "org.dhoota.sos.EXTRA_START_SOS_COUNTDOWN"

enum class MessageType {
    SOS,
    UPDATE,
    CANCEL,
    /**
     * Volatile application receipt sent after admitting an SOS into in-memory state.
     * Kept for backward compatibility; does NOT confirm durable storage.
     */
    RECEIPT,
    /**
     * Durable application-level custody acknowledgement (M2/M3).
     * Sent ONLY AFTER the receiving node has committed the incoming message inside a Room transaction.
     * In protocol v2 (M3), cryptographically signed by the acknowledging device's ECDSA P-256 key.
     * Contains NO victim name, medical information, or coordinates.
     */
    CUSTODY_ACK,
    GOING,
    /**
     * M3 signed identity handshake exchanged immediately after Nearby link establishment.
     * Proves possession of the ECDSA signing private key matching nodeId and carries the
     * device's RSA-2048 encryption public key for key continuity verification.
     */
    IDENTITY_HANDSHAKE
}

data class DhootaMessage(
    val v: Int = PROTOCOL_VERSION,
    val type: MessageType,
    val sosId: String,
    val senderId: String,
    val name: String,
    val lat: Double? = null,
    val lon: Double? = null,
    val accM: Float? = null,
    val fixTimeMs: Long? = null,
    val live: Boolean = false,
    val sentMs: Long,
    val hops: Int = 0,
    /** Optional M2 durable custody ACK fields (omitted on non-ACK messages for wire compatibility). */
    val ackId: String? = null,
    val ackMessageKey: String? = null,
    val originalSenderId: String? = null,
    /** Optional M3 cryptographic security & replay protection fields (omitted on v1 messages). */
    val messageId: String? = null,
    val eventSeq: Long = 0L,
    val expiresAtMs: Long? = null,
    val payloadDigest: String? = null,
    val destinationPolicy: String? = null,
    val originPublicKey: String? = null,
    val originSignature: String? = null,
    val encryptionPublicKey: String? = null,
    val encryptedPayload: String? = null,
    val encryptedPayloadIv: String? = null,
    val wrappedKeys: String? = null,
    val relayAttestation: String? = null,
    val ackType: String? = null,
    val ackReceiverFingerprint: String? = null,
    /** Optional M4 responder feedback subtype (RESPONDER_ACK, ASSISTANCE_ACCEPTED, PHYSICAL_ARRIVAL_REPORTED, RESOLUTION_REPORTED). */
    val feedbackType: String? = null
)

data class ParsedEndpointName(
    val displayName: String,
    val nodeId: String
)

object DhootaProtocol {
    private const val ID_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
    private val random = SecureRandom()

    fun generateNodeId(): String = buildString(8) {
        repeat(8) { append(ID_ALPHABET[random.nextInt(ID_ALPHABET.length)]) }
    }

    fun generateSosId(nowMs: Long = System.currentTimeMillis()): String {
        val suffix = buildString(6) {
            repeat(6) { append(ID_ALPHABET[random.nextInt(ID_ALPHABET.length)]) }
        }
        return "sos_${nowMs}_$suffix"
    }

    fun generateMessageId(type: MessageType, nowMs: Long = System.currentTimeMillis()): String {
        val suffix = buildString(10) {
            repeat(10) { append(ID_ALPHABET[random.nextInt(ID_ALPHABET.length)]) }
        }
        return "msg_${type.name.lowercase()}_${nowMs}_$suffix"
    }

    /**
     * Privacy-safe Nearby discovery advertisement (M3 Section J).
     * Exposes ONLY the static app prefix and opaque cryptographic nodeId — NEVER user name,
     * victim identity, phone number, GPS location, or medical information.
     */
    fun formatPrivacySafeAdvertisedName(nodeId: String): String {
        val cleanNodeId = nodeId.trim().ifEmpty { "unknown" }
        return "DHOOTA|$cleanNodeId"
    }

    /**
     * Legacy advertisement formatter retained for backward compatibility with existing unit tests.
     * Production Nearby advertising uses [formatPrivacySafeAdvertisedName] instead.
     */
    fun formatAdvertisedName(displayName: String, nodeId: String): String {
        val cleanName = displayName.trim().ifEmpty { "DHOOTA User" }
        return "$cleanName|$nodeId"
    }

    /**
     * Parses "<prefix-or-name>|<nodeId>" by splitting on the LAST "|" so names
     * containing "|" are preserved cleanly.
     */
    fun parseAdvertisedName(raw: String): ParsedEndpointName {
        val lastPipe = raw.lastIndexOf('|')
        if (lastPipe <= 0 || lastPipe == raw.lastIndex) {
            val trimmed = raw.trim().ifEmpty { "Nearby Phone" }
            return ParsedEndpointName(displayName = trimmed, nodeId = trimmed)
        }
        val name = raw.substring(0, lastPipe).trim().ifEmpty { "Nearby Phone" }
        val nodeId = raw.substring(lastPipe + 1).trim().ifEmpty { name }
        return ParsedEndpointName(displayName = name, nodeId = nodeId)
    }

    /**
     * Deterministic tie-break: only the phone with the lexicographically smaller nodeId
     * initiates requestConnection immediately; the larger nodeId waits ~3s as fallback.
     */
    fun shouldInitiateImmediately(localNodeId: String, remoteNodeId: String): Boolean {
        return localNodeId < remoteNodeId
    }

    fun createCustodyAck(
        acknowledgedMessageKey: String,
        sosId: String,
        originalSenderNodeId: String,
        acknowledgingNodeId: String,
        nowMs: Long = System.currentTimeMillis()
    ): DhootaMessage {
        val ackId = "ack|$acknowledgedMessageKey|$acknowledgingNodeId"
        return DhootaMessage(
            v = PROTOCOL_VERSION,
            type = MessageType.CUSTODY_ACK,
            sosId = sosId,
            senderId = acknowledgingNodeId,
            name = "",
            lat = null,
            lon = null,
            accM = null,
            fixTimeMs = null,
            live = false,
            sentMs = nowMs,
            hops = 0,
            ackId = ackId,
            ackMessageKey = acknowledgedMessageKey,
            originalSenderId = originalSenderNodeId
        )
    }

    fun encode(msg: DhootaMessage): ByteArray = encodeToString(msg).toByteArray(Charsets.UTF_8)

    fun encodeToString(msg: DhootaMessage): String {
        val sb = StringBuilder(384)
        sb.append('{')
        sb.append("\"v\":").append(msg.v)
        sb.append(",\"type\":\"").append(msg.type.name).append('"')
        sb.append(",\"sosId\":\"").append(escapeJson(msg.sosId)).append('"')
        sb.append(",\"senderId\":\"").append(escapeJson(msg.senderId)).append('"')
        sb.append(",\"name\":\"").append(escapeJson(msg.name)).append('"')
        sb.append(",\"lat\":").append(msg.lat?.toString() ?: "null")
        sb.append(",\"lon\":").append(msg.lon?.toString() ?: "null")
        sb.append(",\"accM\":").append(msg.accM?.toString() ?: "null")
        sb.append(",\"fixTimeMs\":").append(msg.fixTimeMs?.toString() ?: "null")
        sb.append(",\"live\":").append(msg.live)
        sb.append(",\"sentMs\":").append(msg.sentMs)
        sb.append(",\"hops\":").append(msg.hops)
        if (msg.ackId != null) {
            sb.append(",\"ackId\":\"").append(escapeJson(msg.ackId)).append('"')
        }
        if (msg.ackMessageKey != null) {
            sb.append(",\"ackMessageKey\":\"").append(escapeJson(msg.ackMessageKey)).append('"')
        }
        if (msg.originalSenderId != null) {
            sb.append(",\"originalSenderId\":\"").append(escapeJson(msg.originalSenderId)).append('"')
        }
        if (msg.messageId != null) {
            sb.append(",\"messageId\":\"").append(escapeJson(msg.messageId)).append('"')
        }
        if (msg.v >= SECURITY_PROTOCOL_VERSION || msg.eventSeq != 0L) {
            sb.append(",\"eventSeq\":").append(msg.eventSeq)
        }
        if (msg.expiresAtMs != null) {
            sb.append(",\"expiresAtMs\":").append(msg.expiresAtMs)
        }
        if (msg.payloadDigest != null) {
            sb.append(",\"payloadDigest\":\"").append(escapeJson(msg.payloadDigest)).append('"')
        }
        if (msg.destinationPolicy != null) {
            sb.append(",\"destinationPolicy\":\"").append(escapeJson(msg.destinationPolicy)).append('"')
        }
        if (msg.originPublicKey != null) {
            sb.append(",\"originPublicKey\":\"").append(escapeJson(msg.originPublicKey)).append('"')
        }
        if (msg.originSignature != null) {
            sb.append(",\"originSignature\":\"").append(escapeJson(msg.originSignature)).append('"')
        }
        if (msg.encryptionPublicKey != null) {
            sb.append(",\"encryptionPublicKey\":\"").append(escapeJson(msg.encryptionPublicKey)).append('"')
        }
        if (msg.encryptedPayload != null) {
            sb.append(",\"encryptedPayload\":\"").append(escapeJson(msg.encryptedPayload)).append('"')
        }
        if (msg.encryptedPayloadIv != null) {
            sb.append(",\"encryptedPayloadIv\":\"").append(escapeJson(msg.encryptedPayloadIv)).append('"')
        }
        if (msg.wrappedKeys != null) {
            sb.append(",\"wrappedKeys\":\"").append(escapeJson(msg.wrappedKeys)).append('"')
        }
        if (msg.relayAttestation != null) {
            sb.append(",\"relayAttestation\":\"").append(escapeJson(msg.relayAttestation)).append('"')
        }
        if (msg.ackType != null) {
            sb.append(",\"ackType\":\"").append(escapeJson(msg.ackType)).append('"')
        }
        if (msg.ackReceiverFingerprint != null) {
            sb.append(",\"ackReceiverFingerprint\":\"").append(escapeJson(msg.ackReceiverFingerprint)).append('"')
        }
        if (msg.feedbackType != null) {
            sb.append(",\"feedbackType\":\"").append(escapeJson(msg.feedbackType)).append('"')
        }
        sb.append('}')
        return sb.toString()
    }

    fun decode(bytes: ByteArray): DhootaMessage? {
        if (bytes.isEmpty() || bytes.size > MAX_WIRE_MESSAGE_BYTES) return null
        return decodeFromString(bytes.toString(Charsets.UTF_8))
    }

    fun decodeFromString(json: String): DhootaMessage? {
        if (json.isBlank() || json.toByteArray(Charsets.UTF_8).size > MAX_WIRE_MESSAGE_BYTES) return null
        val fields = parseFlatJsonObject(json) ?: return null
        val version = (fields["v"] as? Number)?.toInt() ?: PROTOCOL_VERSION
        if (version != PROTOCOL_VERSION && version != SECURITY_PROTOCOL_VERSION) return null
        val typeStr = fields["type"] as? String ?: return null
        val type = runCatching { MessageType.valueOf(typeStr) }.getOrNull() ?: return null
        val sosId = (fields["sosId"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val name = (fields["name"] as? String) ?: ""
        val senderId = (fields["senderId"] as? String)?.takeIf { it.isNotBlank() }
            ?: if (version == PROTOCOL_VERSION) name.ifBlank { "unknown" } else return null
        val lat = (fields["lat"] as? Number)?.toDouble()
        val lon = (fields["lon"] as? Number)?.toDouble()
        val accM = (fields["accM"] as? Number)?.toFloat()
        val fixTimeMs = (fields["fixTimeMs"] as? Number)?.toLong()
        val live = (fields["live"] as? Boolean) ?: false
        val sentMs = (fields["sentMs"] as? Number)?.toLong() ?: 0L
        val rawHops = (fields["hops"] as? Number)?.toInt() ?: 0
        val hops = if (version == PROTOCOL_VERSION) rawHops.coerceAtLeast(0) else rawHops
        val ackId = (fields["ackId"] as? String)?.takeIf { it.isNotBlank() }
        val ackMessageKey = (fields["ackMessageKey"] as? String)?.takeIf { it.isNotBlank() }
        val originalSenderId = (fields["originalSenderId"] as? String)?.takeIf { it.isNotBlank() }
        val messageId = (fields["messageId"] as? String)?.takeIf { it.isNotBlank() }
        val eventSeq = (fields["eventSeq"] as? Number)?.toLong() ?: 0L
        val expiresAtMs = (fields["expiresAtMs"] as? Number)?.toLong()
        val payloadDigest = (fields["payloadDigest"] as? String)?.takeIf { it.isNotBlank() }
        val destinationPolicy = (fields["destinationPolicy"] as? String)?.takeIf { it.isNotBlank() }
        val originPublicKey = (fields["originPublicKey"] as? String)?.takeIf { it.isNotBlank() }
        val originSignature = (fields["originSignature"] as? String)?.takeIf { it.isNotBlank() }
        val encryptionPublicKey = (fields["encryptionPublicKey"] as? String)?.takeIf { it.isNotBlank() }
        val encryptedPayload = (fields["encryptedPayload"] as? String)?.takeIf { it.isNotBlank() }
        val encryptedPayloadIv = (fields["encryptedPayloadIv"] as? String)?.takeIf { it.isNotBlank() }
        val wrappedKeys = (fields["wrappedKeys"] as? String)?.takeIf { it.isNotBlank() }
        val relayAttestation = (fields["relayAttestation"] as? String)?.takeIf { it.isNotBlank() }
        val ackType = (fields["ackType"] as? String)?.takeIf { it.isNotBlank() }
        val ackReceiverFingerprint = (fields["ackReceiverFingerprint"] as? String)?.takeIf { it.isNotBlank() }
        val feedbackType = (fields["feedbackType"] as? String)?.takeIf { it.isNotBlank() }
        return DhootaMessage(
            v = version,
            type = type,
            sosId = sosId,
            senderId = senderId,
            name = name,
            lat = lat,
            lon = lon,
            accM = accM,
            fixTimeMs = fixTimeMs,
            live = live,
            sentMs = sentMs,
            hops = hops,
            ackId = ackId,
            ackMessageKey = ackMessageKey,
            originalSenderId = originalSenderId,
            messageId = messageId,
            eventSeq = eventSeq,
            expiresAtMs = expiresAtMs,
            payloadDigest = payloadDigest,
            destinationPolicy = destinationPolicy,
            originPublicKey = originPublicKey,
            originSignature = originSignature,
            encryptionPublicKey = encryptionPublicKey,
            encryptedPayload = encryptedPayload,
            encryptedPayloadIv = encryptedPayloadIv,
            wrappedKeys = wrappedKeys,
            relayAttestation = relayAttestation,
            ackType = ackType,
            ackReceiverFingerprint = ackReceiverFingerprint,
            feedbackType = feedbackType
        )
    }

    private fun escapeJson(value: String): String = buildString(value.length + 4) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }

    private fun parseFlatJsonObject(input: String): Map<String, Any?>? {
        var i = 0
        val n = input.length

        fun skipWs() {
            while (i < n && input[i].isWhitespace()) i++
        }

        fun parseString(): String? {
            if (i >= n || input[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = input[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= n) return null
                        when (val esc = input[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > n) return null
                                val hex = input.substring(i, i + 4)
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: return null)
                                i += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        fun parseValue(): Pair<Boolean, Any?> {
            skipWs()
            if (i >= n) return false to null
            return when (input[i]) {
                '"' -> {
                    val s = parseString()
                    if (s != null) true to s else false to null
                }
                't' -> if (input.startsWith("true", i)) {
                    i += 4
                    true to true
                } else false to null
                'f' -> if (input.startsWith("false", i)) {
                    i += 5
                    true to false
                } else false to null
                'n' -> if (input.startsWith("null", i)) {
                    i += 4
                    true to null
                } else false to null
                '-', in '0'..'9' -> {
                    val start = i
                    if (input[i] == '-') i++
                    while (i < n && input[i].isDigit()) i++
                    var isFloat = false
                    if (i < n && input[i] == '.') {
                        isFloat = true
                        i++
                        while (i < n && input[i].isDigit()) i++
                    }
                    if (i < n && (input[i] == 'e' || input[i] == 'E')) {
                        isFloat = true
                        i++
                        if (i < n && (input[i] == '+' || input[i] == '-')) i++
                        while (i < n && input[i].isDigit()) i++
                    }
                    val token = input.substring(start, i)
                    val num: Number? = if (isFloat) token.toDoubleOrNull() else token.toLongOrNull() ?: token.toDoubleOrNull()
                    if (num != null) true to num else false to null
                }
                else -> false to null
            }
        }

        skipWs()
        if (i >= n || input[i] != '{') return null
        i++
        val result = LinkedHashMap<String, Any?>()
        skipWs()
        if (i < n && input[i] == '}') return result
        while (i < n) {
            skipWs()
            val key = parseString() ?: return null
            skipWs()
            if (i >= n || input[i] != ':') return null
            i++
            val (ok, value) = parseValue()
            if (!ok) return null
            result[key] = value
            skipWs()
            if (i >= n) return null
            when (input[i]) {
                ',' -> i++
                '}' -> {
                    i++
                    return result
                }
                else -> return null
            }
        }
        return null
    }
}

object NearbyStatusFormatter {
    // Standard com.google.android.gms.nearby.connection.ConnectionsStatusCodes values
    const val STATUS_OK = 0
    const val STATUS_ALREADY_ADVERTISING = 8001
    const val STATUS_ALREADY_DISCOVERING = 8002
    const val STATUS_ALREADY_CONNECTED_TO_ENDPOINT = 8003
    const val STATUS_OUT_OF_ORDER_API_CALL = 8004
    const val STATUS_BLUETOOTH_ERROR = 8007
    const val STATUS_ALREADY_HAVE_ACTIVE_STRATEGY = 8008
    const val STATUS_CONNECTION_REJECTED = 8009
    const val STATUS_ENDPOINT_IO_ERROR = 8010
    const val STATUS_ENDPOINT_UNKNOWN = 8011
    const val STATUS_API_CONNECTION_FAILED_ALREADY_IN_USE = 8012
    const val STATUS_MISSING_PERMISSION_BLUETOOTH = 8030
    const val STATUS_MISSING_PERMISSION_BLUETOOTH_ADMIN = 8031
    const val STATUS_MISSING_PERMISSION_ACCESS_WIFI_STATE = 8032
    const val STATUS_MISSING_PERMISSION_CHANGE_WIFI_STATE = 8033
    const val STATUS_MISSING_PERMISSION_ACCESS_COARSE_LOCATION = 8034
    const val STATUS_MISSING_PERMISSION_ACCESS_FINE_LOCATION = 8036
    const val STATUS_MISSING_PERMISSION_NEARBY_WIFI_DEVICES = 8037
    const val STATUS_MISSING_PERMISSION_BLUETOOTH_SCAN = 8038
    const val STATUS_MISSING_PERMISSION_BLUETOOTH_ADVERTISE = 8039
    const val STATUS_MISSING_PERMISSION_BLUETOOTH_CONNECT = 8040
    const val STATUS_RADIO_ERROR = 8007
    const val STATUS_ERROR = 13
    const val STATUS_TIMEOUT = 15

    fun formatStatusCode(code: Int): String = when (code) {
        STATUS_OK -> "Ready"
        STATUS_ALREADY_ADVERTISING -> "Already advertising to nearby phones"
        STATUS_ALREADY_DISCOVERING -> "Already scanning for nearby phones"
        STATUS_ALREADY_CONNECTED_TO_ENDPOINT -> "Already connected to nearby phone"
        STATUS_OUT_OF_ORDER_API_CALL -> "Nearby radio busy — retrying"
        STATUS_BLUETOOTH_ERROR -> "Bluetooth or Wi-Fi radio error — check both are on"
        STATUS_ALREADY_HAVE_ACTIVE_STRATEGY -> "Nearby radio already active"
        STATUS_CONNECTION_REJECTED -> "Nearby phone declined connection"
        STATUS_ENDPOINT_IO_ERROR -> "Connection interrupted — retrying"
        STATUS_ENDPOINT_UNKNOWN -> "Nearby phone moved out of range"
        STATUS_API_CONNECTION_FAILED_ALREADY_IN_USE -> "Nearby radio in use by another app"
        STATUS_MISSING_PERMISSION_BLUETOOTH,
        STATUS_MISSING_PERMISSION_BLUETOOTH_ADMIN,
        STATUS_MISSING_PERMISSION_BLUETOOTH_SCAN,
        STATUS_MISSING_PERMISSION_BLUETOOTH_ADVERTISE,
        STATUS_MISSING_PERMISSION_BLUETOOTH_CONNECT -> "Bluetooth permission missing"
        STATUS_MISSING_PERMISSION_ACCESS_WIFI_STATE,
        STATUS_MISSING_PERMISSION_CHANGE_WIFI_STATE,
        STATUS_MISSING_PERMISSION_NEARBY_WIFI_DEVICES -> "Nearby Wi-Fi permission missing"
        STATUS_MISSING_PERMISSION_ACCESS_COARSE_LOCATION,
        STATUS_MISSING_PERMISSION_ACCESS_FINE_LOCATION -> "Location permission missing"
        STATUS_TIMEOUT -> "Connection timed out — retrying"
        STATUS_ERROR -> "Nearby connection error — check Bluetooth and Wi-Fi"
        else -> "Nearby status error (code $code)"
    }
}

object RadarMath {
    private const val EARTH_RADIUS_M = 6_371_000.0
    val RADAR_RINGS_METERS = listOf(10, 50, 100, 500, 1000)

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(rLat1) * cos(rLat2) * sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
        val deg = Math.toDegrees(atan2(y, x))
        return (((deg % 360.0) + 360.0) % 360.0).toFloat()
    }

    fun relativeArrowAngle(bearingDegrees: Float, headingDegrees: Float): Float {
        return (((bearingDegrees - headingDegrees) % 360f) + 360f) % 360f
    }

    fun selectRadarScaleMeters(distanceMeters: Double?): Int {
        if (distanceMeters == null || distanceMeters <= 0.0) return 100
        return RADAR_RINGS_METERS.firstOrNull { distanceMeters <= it.toDouble() } ?: RADAR_RINGS_METERS.last()
    }

    fun formatDistance(meters: Double): String = when {
        meters < 1000.0 -> "${meters.roundToInt()} m"
        else -> String.format(java.util.Locale.US, "%.1f km", meters / 1000.0)
    }

    fun formatElapsed(sinceMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val diffSec = ((nowMs - sinceMs) / 1000L).coerceAtLeast(0L)
        val mins = diffSec / 60L
        val secs = diffSec % 60L
        val hours = mins / 60L
        return when {
            hours > 0L -> "${hours}h ${mins % 60}m ago"
            mins > 0L -> "${mins}m ${secs}s ago"
            else -> "${secs}s ago"
        }
    }
}
