plugins {
    java
    id("org.springframework.boot") version "4.2.0"
    id("org.graalvm.buildtools.native") version "1.1.21"
}

group = "pro.duelme"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-data-mongodb")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11.1")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.0")
    // web3j powers the dev-only testnet faucet (signing + JSON-RPC). Kept in
    // core deps so JVM + native builds both include it; on-off is gated at
    // runtime inside FaucetService via `duelme.faucet.enabled`.
    // Since 4.13 web3j also pulls in the AWS SDK (KMS, with its own Netty 4.1
    // client and Apache httpclient) for HSMAwsKMSRequestProcessor alone. The
    // faucet signs with a local key, so the SDK would only add weight. Netty 4.2
    // stays: web3j's crypto module needs it through tuweni and vert.x.
    implementation("org.web3j:core:4.14.0") {
        exclude(group = "software.amazon.awssdk")
    }

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("de.flapdoodle.embed:de.flapdoodle.embed.mongo.spring4x:4.33.0")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// NOTE: Do NOT disable the `jar` task. Spring Boot 4 produces both `bootJar`
// (fat) and `jar` (plain classes-only). The plain jar is required by the
// `org.graalvm.buildtools.native` plugin to assemble the native-image
// classpath — disabling it makes `nativeCompile` fail with
// "Main entry point class 'pro.duelme.backend.BackendApplication' neither
// found on classpath". The Dockerfile glob `build/libs/*-SNAPSHOT.jar` and
// the upload-artifact glob both correctly match only the fat jar (the plain
// jar's filename ends with `-plain.jar`, not `-SNAPSHOT.jar`), so the plain
// jar's presence in build/libs/ is harmless.

// ---------------------------------------------------------------------------
// JVM mode: optimization flags applied via bootRun (local development)
// ---------------------------------------------------------------------------
val jvmOptFlags = listOf(
    // Compact Object Headers (Project Lilliput, JEP 519) — shrinks every
    // object header from 12 → 8 bytes, improving cache locality and reducing
    // GC pressure.  Product feature since JDK 25.
    "-XX:+UseCompactObjectHeaders",

    // Generational ZGC — sub-millisecond GC pauses regardless of heap size.
    // Non-generational mode was removed in JDK 24 (JEP 490); this flag
    // selects the only remaining (generational) implementation.
    "-XX:+UseZGC",
)

tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    jvmArgs = jvmOptFlags
}

// Skip AOT processing for Docker/JVM builds (AOT bakes property defaults at
// build time, preventing runtime overrides like MONGODB_URI in containers).
// Native image builds still use AOT via nativeCompile.
if (project.hasProperty("skip.aot")) {
    tasks.named("processAot") { enabled = false }
    tasks.named("compileAotJava") { enabled = false }
    tasks.named("processAotResources") { enabled = false }
    tasks.named("processTestAot") { enabled = false }
    tasks.named("compileAotTestJava") { enabled = false }
    tasks.named("processAotTestResources") { enabled = false }
}

// ---------------------------------------------------------------------------
// Native image configuration
// ---------------------------------------------------------------------------
graalvmNative {
    binaries {
        named("main") {
            buildArgs.addAll(
                "-O2",
                "--gc=serial",
                "-march=compatibility",
                // BouncyCastle (pulled in by web3j for secp256k1) does most of
                // its provider setup in a static initializer. In a GraalVM
                // native image that init fails at runtime because JCA provider
                // registration expects classpath discovery that works
                // differently under native image. Force BC and the web3j
                // crypto entry class (whose static block registers the BC
                // provider) to initialize at build time, so the work is done
                // during compilation and the runtime binary just uses the
                // already-registered provider.
                "--initialize-at-build-time=org.bouncycastle",
                "--initialize-at-build-time=org.web3j.crypto.Keys",
                // DRBG random generators MUST seed entropy at runtime — build
                // time init would bake a deterministic seed into the image.
                "--initialize-at-run-time=org.bouncycastle.jcajce.provider.drbg.DRBG\$Default",
                "--initialize-at-run-time=org.bouncycastle.jcajce.provider.drbg.DRBG\$NonceAndIV",
            )
        }
        named("test") {
            buildArgs.addAll(
                "-O0",
                "--gc=serial",
            )
        }
    }
}
