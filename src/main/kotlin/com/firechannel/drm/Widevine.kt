package com.firechannel.drm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText

/**
 * Where a title's Widevine licenses come from. fc-drm-server can't mint Widevine licenses itself (that needs a
 * Widevine license agreement), so after its own checks it forwards the challenge to this upstream. Dev points at
 * Google's public test proxy for Google's demo content; production would point at our Widevine license service.
 */
@Serializable
data class WidevineSource(val titleId: String, val licenseUrl: String, val tier: Tier)

class WidevineSources(sources: List<WidevineSource>) {
    private val byTitle = sources.associateBy { it.titleId }
    fun find(titleId: String): WidevineSource? = byTitle[titleId]

    companion object {
        fun load(path: Path) = WidevineSources(Json.decodeFromString<List<WidevineSource>>(path.readText()))
    }
}

class UpstreamResponse(val status: Int, val body: ByteArray)

fun interface LicenseUpstream {
    suspend fun post(url: String, body: ByteArray): UpstreamResponse
}

/** Real upstream over HTTP. A slow upstream sits on the critical path to first frame, so the timeout is short. */
class HttpUpstream(private val timeout: Duration = Duration.ofSeconds(5)) : LicenseUpstream {
    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()
    override suspend fun post(url: String, body: ByteArray): UpstreamResponse {
        val req = HttpRequest.newBuilder(URI(url)).timeout(timeout)
            .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val res = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
        return UpstreamResponse(res.statusCode(), res.body())
    }
}

/** Widevine's service-certificate request: players send these 2 bytes before the real license challenge. */
fun isServiceCertificateRequest(body: ByteArray) = body.size == 2 && body[0] == 0x08.toByte() && body[1] == 0x04.toByte()
