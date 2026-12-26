import com.android.build.api.artifact.SingleArtifact

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    // Publishing to Maven Central via the Central Portal. Auto-detects the Android
    // library platform and builds the release AAR + sources jar + javadoc jar +
    // signs + uploads — everything Central requires. Replaces the hand-rolled
    // maven-publish + GitHub Packages block.
    id("com.vanniktech.maven.publish")
}

// Maven coordinate = tools.onelo:onelo-android (reverse-DNS of onelo.tools, the
// namespace verified on central.sonatype.com). `version` is the line the Publish
// SDK / Release workflows grep, so keep the `version = "…"` shape.
group = "tools.onelo"
version = "1.62.1"

android {
    namespace = "com.onelo.android"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        targetSdk = 34
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // The app ConsumerRulesTest minifies together with the SDK (#1901).
    sourceSets["test"].kotlin.srcDir("src/test/r8")

    // NB: no `android.publishing.singleVariant` here — the vanniktech plugin's
    // auto-detected AndroidSingleVariantLibrary configures the `release` variant +
    // sources jar itself. Declaring it here as well makes AGP throw "variant is
    // already published".
}

// #1901 — ConsumerRulesTest checks the rules an app really receives: the release
// AAR's own proguard.txt, applied by the very R8 this AGP version ships. So every
// unit-test run builds the release AAR first and gets both paths as system properties.
val releaseAar = objects.fileProperty()
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        releaseAar.set(variant.artifacts.get(SingleArtifact.AAR))
    }
}
// R8 lives in AGP's `builder` artifact, already on the root project's plugin classpath.
val r8Jar = provider {
    rootProject.buildscript.configurations["classpath"].resolvedConfiguration.resolvedArtifacts
        .single { it.moduleVersion.id.group == "com.android.tools.build" && it.name == "builder" }
        .file
}
tasks.withType<Test>().configureEach {
    inputs.file(releaseAar).withPropertyName("releaseAar").withPathSensitivity(PathSensitivity.NONE)
    inputs.file(r8Jar).withPropertyName("r8Jar").withPathSensitivity(PathSensitivity.NONE)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf("-Donelo.releaseAar=${releaseAar.get().asFile}", "-Donelo.r8Jar=${r8Jar.get()}")
        },
    )
}

dependencies {
    implementation("androidx.security:security-crypto:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.7.3")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.play:integrity:1.3.0")

    testImplementation("junit:junit:4.13.2")
    // Real org.json on the unit-test classpath. The android.jar bundled with the
    // JVM test runtime is a STUB whose every method throws "not mocked", so code
    // that builds a JSONObject (the monitor's batch payload) silently takes its
    // error path instead of running. This makes the transport tests exercise the
    // real encode → send path.
    testImplementation("org.json:json:20231013")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
}

mavenPublishing {
    // Central Portal (the OSSRH successor). vanniktech 0.34.0's argument-less
    // publishToMavenCentral() already targets the Central Portal — the SonatypeHost
    // enum was removed by 0.34.0, so there is nothing to pass for WHICH host.
    // Credentials + GPG come from mavenCentralUsername/Password +
    // signingInMemoryKey* (set in CI as ORG_GRADLE_PROJECT_* env vars — never
    // committed).
    //
    // `true` = automaticRelease. Without it, this call only STAGES + VALIDATES the
    // deployment on the Central Portal and leaves it sitting in "pending" — a
    // human still has to open central.sonatype.com/publishing/deployments and
    // click Publish. release-android.yml already printed "✅ Published" on every
    // run regardless (the Gradle task succeeded), so this sat undetected for a
    // week: five green releases (1.36.0 → 1.39.1) queued up, and Maven Central
    // never moved past the one version someone happened to click through by hand
    // on 2026-08-14 (found 2026-08-20 while chasing a magic-link SDK bug).
    publishToMavenCentral(true)
    signAllPublications()

    coordinates(group.toString(), "onelo-android", version.toString())

    pom {
        name.set("Onelo Android SDK")
        description.set("Official Onelo SDK for Android — auth, features, monitor, paywall, feedback, consent.")
        url.set("https://github.com/onelo-tools/onelo-android")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("onelo")
                name.set("Onelo")
                url.set("https://onelo.tools")
            }
        }
        scm {
            url.set("https://github.com/onelo-tools/onelo-android")
            connection.set("scm:git:git://github.com/onelo-tools/onelo-android.git")
            developerConnection.set("scm:git:ssh://git@github.com/onelo-tools/onelo-android.git")
        }
    }
}
