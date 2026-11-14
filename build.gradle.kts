plugins { alias(libs.plugins.kotlin.jvm); alias(libs.plugins.kotlin.serialization); alias(libs.plugins.ktor) }
group = "com.firechannel"; version = "0.1.0"
application { mainClass.set("com.firechannel.drm.MainKt") }
kotlin { jvmToolchain(17) }
dependencies {
    implementation(libs.ktor.server.core); implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation); implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging); implementation(libs.ktor.server.cors); implementation(libs.ktor.serialization.json)
    implementation(libs.serialization.json); implementation(libs.logback)
    testImplementation(libs.ktor.server.test.host); testImplementation(libs.kotlin.test)
}
tasks.test { reports.junitXml.required.set(true) }

// Microbenchmarks live outside src/test so they never gate CI.
sourceSets { create("bench") { compileClasspath += sourceSets["main"].output + configurations["runtimeClasspath"]; runtimeClasspath += output + compileClasspath } }
tasks.register<JavaExec>("auditBench") { classpath = sourceSets["bench"].runtimeClasspath; mainClass.set("com.firechannel.drm.AuditBenchKt") }
tasks.register<JavaExec>("consumptionReport") { classpath = sourceSets["main"].runtimeClasspath; mainClass.set("com.firechannel.drm.ConsumptionReportKt") }
