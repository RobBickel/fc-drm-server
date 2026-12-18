package com.firechannel.drm

import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** Mutable clock so lease and token expiry are tested without sleeping. */
class FakeClock(var now: Instant = Instant.parse("2026-11-10T12:00:00Z")) : Clock() {
    override fun instant() = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    fun advance(d: Duration) { now = now.plus(d) }
}

const val SECRET = "test-secret-not-for-production-0123456789"
// Test keys only (CLAUDE.md §3). Hex, 16 bytes.
val SD_KEY = ContentKey(kidHex = "0123456789abcdef0123456789abcdef", keyHex = "00112233445566778899aabbccddeeff", titleId = "frog-prince", tier = Tier.SD)
val HD_KEY = ContentKey(kidHex = "fedcba9876543210fedcba9876543210", keyHex = "ffeeddccbbaa99887766554433221100", titleId = "frog-prince", tier = Tier.HD)
val OTHER_TITLE_KEY = ContentKey(kidHex = "11111111111111111111111111111111", keyHex = "22222222222222222222222222222222", titleId = "sintel", tier = Tier.SD)

fun testDeps(clock: FakeClock = FakeClock(), softwareMaxTier: Tier = Tier.SD, maxStreams: Int = 2, dev: Boolean = false, corsOrigins: List<String> = emptyList(),
             widevine: WidevineSources = WidevineSources(emptyList()), upstream: LicenseUpstream = LicenseUpstream { _, _ -> error("no upstream in this test") }) = Deps(
    tokens = Tokens(SECRET.toByteArray(), clock),
    keys = KeyStore(listOf(SD_KEY, HD_KEY, OTHER_TITLE_KEY)),
    policy = Policy(softwareMaxTier = softwareMaxTier),
    leases = Leases(maxStreams, Duration.ofMinutes(10), clock),
    audit = AuditLog(Files.createTempFile("drm", ".audit.jsonl"), clock),
    clock = clock,
    dev = dev,
    corsOrigins = corsOrigins,
    widevine = widevine,
    upstream = upstream,
)

fun Deps.token(sub: String = "acct-1", sid: String = "sess-1", tid: String = "frog-prince", ttl: Duration = Duration.ofMinutes(30), ter: String? = "US") =
    tokens.mint(Entitlement(sub = sub, dev = "dev-1", tid = tid, sid = sid, exp = clock.instant().plus(ttl).epochSecond, ter = ter))

val TITLES = listOf(TitleInfo("frog-prince", runtimeSec = 100, rightsHolder = "Storyforge"), TitleInfo("sintel", runtimeSec = 888, rightsHolder = "Blender Foundation"))
