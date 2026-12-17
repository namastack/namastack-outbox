plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    jacoco
}

description = "namastack-outbox-observability"

dependencies {
    api(project(":namastack-outbox-observability-api"))
    implementation(project(":namastack-outbox-core"))

    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.autoconfigure)
    implementation(libs.spring.boot.tracing)
    implementation(libs.micrometer.core)
    implementation(libs.micrometer.observation)
    implementation(libs.slf4j.api)

    compileOnly(libs.micrometer.tracing)

    testImplementation(project(":namastack-outbox-starter-jdbc"))
    testImplementation(libs.spring.boot.starter.jdbc.test)
    testImplementation(libs.spring.boot.metrics)
    testImplementation(libs.jackson.module.kotlin)
    testImplementation(libs.h2)
    testImplementation(libs.mockk)
    testImplementation(libs.micrometer.registry.prometheus)
    testImplementation(libs.micrometer.tracing.bridge.otel)
    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(libs.kotlin.reflect)
    testRuntimeOnly(libs.junit.platform.launcher)
}
