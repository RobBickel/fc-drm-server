package com.firechannel.drm

import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.nio.file.Path
import java.time.Clock
import java.time.Duration

/** Configuration comes from the environment only. Secrets are never defaulted outside DRM_ENV=dev. */
fun main() {
    val env = System.getenv()
    val dev = env["DRM_ENV"] == "dev"
    val secret = env["DRM_TOKEN_SECRET"] ?: if (dev) "dev-only-secret-change-me-0123456789abcdef" else error("DRM_TOKEN_SECRET is required")
    val clock = Clock.systemUTC()
    val deps = Deps(
        tokens = Tokens(secret.toByteArray(), clock),
        keys = KeyStore.load(Path.of(env["DRM_KEYS_FILE"] ?: if (dev) "fixtures/test-keys.json" else error("DRM_KEYS_FILE is required"))),
        policy = Policy(softwareMaxTier = Tier.valueOf(env["DRM_SOFTWARE_MAX_TIER"] ?: "SD")),
        leases = Leases(env["DRM_MAX_STREAMS"]?.toInt() ?: 2, Duration.ofMinutes(env["DRM_LEASE_MINUTES"]?.toLong() ?: 10), clock),
        // 8 independent chains by default: removes the single-writer ceiling measured on Day 2.
        audit = AuditLog(Path.of(env["DRM_AUDIT_FILE"] ?: "drm.audit.jsonl"), clock, env["DRM_AUDIT_PARTITIONS"]?.toInt() ?: 8),
        clock = clock,
        dev = dev,
        widevine = (env["DRM_WIDEVINE_TITLES_FILE"] ?: if (dev) "fixtures/widevine-titles.json" else null)
            ?.let { WidevineSources.load(Path.of(it)) } ?: WidevineSources(emptyList()),
        corsOrigins = (env["DRM_CORS_ORIGINS"] ?: if (dev) "http://localhost:5173,http://localhost:4173" else "").split(',').map { it.trim() }.filter { it.isNotEmpty() },
    )
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "lease-sweeper").apply { isDaemon = true } }
        .scheduleAtFixedRate({ deps.leases.sweep(); deps.audit.checkpoint() }, 1, 1, java.util.concurrent.TimeUnit.MINUTES)
    embeddedServer(Netty, port = env["PORT"]?.toInt() ?: 8090) { module(deps) }.start(wait = true)
}
