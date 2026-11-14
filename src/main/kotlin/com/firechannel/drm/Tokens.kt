package com.firechannel.drm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.time.Clock
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Serializable
/** Entitlement claims: who (pseudonymous), which device, which title, which playback session, until when.
 * `ter`: ISO 3166-1 alpha-2 territory from the entitlement service, for royalty reporting (IP geolocation is not billing-grade). */
data class Entitlement(val sub: String, val dev: String, val tid: String, val sid: String, val exp: Long, val ter: String? = null)

sealed interface TokenResult {
    data class Valid(val claims: Entitlement) : TokenResult
    data class Invalid(val reason: String) : TokenResult
}

/** HS256 JWTs. Issued by the (future) entitlement service; verified here. Only HS256 is accepted, never "none". */
class Tokens(private val secret: ByteArray, private val clock: Clock) {
    init { require(secret.size >= 32) { "token secret must be at least 32 bytes" } }

    private val b64 = Base64.getUrlEncoder().withoutPadding()
    private val header = b64.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
    private val json = Json { ignoreUnknownKeys = true }

    private fun sign(data: String) = Mac.getInstance("HmacSHA256")
        .apply { init(SecretKeySpec(secret, "HmacSHA256")) }.doFinal(data.toByteArray())

    fun mint(e: Entitlement): String {
        val payload = b64.encodeToString(json.encodeToString(Entitlement.serializer(), e).toByteArray())
        return "$header.$payload.${b64.encodeToString(sign("$header.$payload"))}"
    }

    fun verify(token: String): TokenResult {
        val parts = token.split(".")
        if (parts.size != 3) return TokenResult.Invalid("malformed")
        val (h, p, s) = parts
        return try {
            val alg = json.parseToJsonElement(String(Base64.getUrlDecoder().decode(h))).jsonObject["alg"]?.jsonPrimitive?.content
            if (alg != "HS256") return TokenResult.Invalid("bad_alg")
            if (!MessageDigest.isEqual(sign("$h.$p"), Base64.getUrlDecoder().decode(s))) return TokenResult.Invalid("bad_signature")
            val claims = json.decodeFromString(Entitlement.serializer(), String(Base64.getUrlDecoder().decode(p)))
            if (clock.instant().epochSecond >= claims.exp) TokenResult.Invalid("expired") else TokenResult.Valid(claims)
        } catch (e: IllegalArgumentException) {
            TokenResult.Invalid("malformed")
        } catch (e: kotlinx.serialization.SerializationException) {
            TokenResult.Invalid("malformed")
        }
    }
}
