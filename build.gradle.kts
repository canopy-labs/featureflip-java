plugins {
    `java-library`
    `maven-publish`
    signing
    id("net.thebugmc.gradle.sonatype-central-portal-publisher") version "1.2.4"
}

group = "io.featureflip"
version = "2.16.1"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(11))
    }
    withSourcesJar()
    withJavadocJar()
}

repositories {
    mavenCentral()
}

dependencies {
    api("org.slf4j:slf4j-api:2.0.20")

    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.okhttp3:okhttp-sse:5.5.1")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.23.1")

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("com.squareup.okhttp3:mockwebserver3-junit5:5.5.1")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("org.slf4j:slf4j-simple:2.0.20")
}

// The SDK reports its version in the User-Agent (#4140). publish-java-sdk.yml seds the
// `version` above from the release tag, so stamping it into a resource keeps the two in
// step instead of duplicating it in source, where it would drift (#2141).
tasks.processResources {
    val sdkVersion = project.version.toString()
    inputs.property("version", sdkVersion)
    filesMatching("io/featureflip/client/featureflip-sdk.properties") {
        expand("version" to sdkVersion)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
}

// In-process evaluator microbenchmark (not part of test/check/build):
//   ./gradlew -q benchmarkEvaluation
// Env: FEATUREFLIP_BENCH_WARMUP, FEATUREFLIP_BENCH_ITERATIONS.
tasks.register<JavaExec>("benchmarkEvaluation") {
    group = "verification"
    description = "Runs the in-process flag-evaluation microbenchmark (JSON lines on stdout)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.featureflip.client.internal.EvaluationBenchmark")
}

centralPortal {
    username = System.getenv("MAVEN_USERNAME") ?: ""
    password = System.getenv("MAVEN_PASSWORD") ?: ""

    pom {
        name.set("Featureflip Java SDK")
        description.set("Java SDK for Featureflip - a feature flag SaaS platform")
        // Project homepage, not the source repo — that is what <scm> below is
        // for. Maven Central renders this as the "Project URL" link, so
        // pointing it at the repo cost us the one link the page offers.
        // Matches the sibling android-sdk POM.
        url.set("https://featureflip.io")

        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        developers {
            developer {
                name.set("Featureflip Team")
                organization.set("Canopy Labs LLC")
                organizationUrl.set("https://featureflip.io")
            }
        }

        scm {
            url.set("https://github.com/canopy-labs/featureflip-java")
        }
    }
}

signing {
    val signingKey = findProperty("signing.key") as String? ?: System.getenv("GPG_PRIVATE_KEY")
    val signingPassword = findProperty("signing.password") as String? ?: System.getenv("GPG_PASSPHRASE")
    if (signingKey != null && signingPassword != null) {
        useInMemoryPgpKeys(signingKey, signingPassword)
    }
    sign(publishing.publications)
}
