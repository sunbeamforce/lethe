// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
// A Gradle project outside the Lethe reactor that consumes the staged artifacts like a user (tools/consumer-smoke.sh).
plugins { java }
repositories { maven(url = uri(providers.gradleProperty("lethe.repo").get())); mavenCentral() }
tasks.withType<JavaCompile> { options.release = 17 }
dependencies {
    testImplementation(platform("com.sunbeamforce:lethe-bom:${providers.gradleProperty("lethe.version").get()}"))
    testImplementation("com.sunbeamforce:lethe-junit")
    testImplementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
    // -Plethe.clash=true: an unrelated Chicory 1.6.1 on the class path must not matter (Lethe embeds a relocated copy)
    if (providers.gradleProperty("lethe.clash").isPresent) listOf("runtime", "wasm", "wasi", "log").forEach { testImplementation("com.dylibso.chicory:$it:1.6.1") }
}
tasks.test { useJUnitPlatform(); testLogging { events("passed", "failed"); showStandardStreams = true } }
