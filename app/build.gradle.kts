import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    // The Baseline Profile from :baselineprofile, in src/main/generated/baselineProfiles.
    id("androidx.baselineprofile")
}

fun getProps(propName: String): String {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.exists()) {
        val props = Properties()
        props.load(FileInputStream(propsFile))
        return props.getProperty(propName) ?: ""
    }
    return ""
}

android {
    // JVM unit tests: android.jar is stubs only, so calls like android.util.Log
    // return defaults instead of throwing; org.json comes from the real library.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    namespace = "com.vpn4tv.app"
    compileSdk = 37

    // Per-app language on Android 13+ (Settings > Apps > VPN4TV > Language):
    // AGP writes the LocaleConfig from the res folders, English being the
    // unqualified one (res/resources.properties). Only the app's own languages
    // are packed: without the filter the libraries' translations would come
    // along in dozens of languages the app is not translated into.
    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf("en", "ru", "fa", "zh-rCN", "zh-rTW", "es", "pt", "pt-rPT", "uk", "ar")
    }

    defaultConfig {
        applicationId = "com.vpn4tv.hiddify"
        minSdk = 23
        // Raising it to 37 (Android 17) needs, first: the ACCESS_LOCAL_NETWORK
        // runtime permission for the LAN import server and for the core's own
        // connections to LAN addresses when "Bypass LAN" is off (ask on opening
        // the import screen, with "paste the key" as the way round; do not
        // declare it before 37, Google says); certificate transparency then
        // checks our HTTPS (the own-infra connections by IP with a pinned SNI);
        // and a run on an Android 17 device (memory limiter, BAL, ECH).
        targetSdk = 36
        versionCode = 59200
        versionName = "5.9.2"
        // When the code of this build was committed, seconds since 1970: a device whose clock says less has a wrong
        // clock for certain (bg/DeviceTime). 0 where there is no git: the app then never says so.
        buildConfigField(
            "long", "SOURCE_TIME",
            runCatching {
                providers.exec { commandLine("git", "log", "-1", "--format=%ct") }.standardOutput.asText.get().trim().toLong()
            }.getOrDefault(0L).toString() + "L",
        )
        base.archivesName.set("VPN4TV-Native-${versionName}")

        // libbox.aar ships only armeabi-v7a + arm64-v8a; x86 variants would
        // bloat the AAR by ~160 MB. Declare the restriction explicitly so
        // Play Store marks the bundle as incompatible with x86/x86_64
        // devices (including pre-launch report emulators) instead of
        // trying to install and crashing at onCreate.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("geo.jks")
            storePassword = getProps("KEYSTORE_PASS")
            keyAlias = getProps("ALIAS_NAME")
            keyPassword = getProps("ALIAS_PASS")
        }
    }

    buildTypes {
        debug {
            if (getProps("KEYSTORE_PASS").isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (getProps("KEYSTORE_PASS").isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
            vcsInfo.include = false
        }
    }

    dependenciesInfo {
        includeInApk = false
    }

    splits {
        abi {
            isEnable = true
            isUniversalApk = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
        }
    }

    // Single distribution flavor. ALL self-update / install-from-outside-Play
    // capability has been removed from the codebase entirely (Device & Network
    // Abuse policy — the appcast+APK self-updater got the app suspended). There
    // is no `direct` flavor anymore: the risky second variant was the vector.
    // The bell.a4e.ar sideload build is produced from this same flavor's
    // universal APK — it simply does not auto-update (users redownload manually).
    // Updates for Play users come only via Google Play (see PlayUpdateChecker,
    // the sanctioned in-app-update API).
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    sourceSets {
        getByName("main") {
            aidl.directories.add("src/minApi23/aidl")
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // libbox (sing-box JNI core with embedded xray-core for xhttp/splithttp)
    implementation(files("libs/libbox.aar"))

    // TrustTunnel client (AdGuard, Apache-2.0) — built from source for arm64 +
    // armeabi-v7a at minSdk 24 (see .scripts/build_trusttunnel.sh). Used in
    // SOCKS5 bridge mode under sing-box. Vendored AAR like libbox. slf4j-api is
    // its only hard transitive dep (via NativeLogger); we ship no binding so
    // slf4j no-ops (logback-android is JitPack-only — skipped).
    implementation(files("libs/trusttunnel-client.aar"))
    implementation("org.slf4j:slf4j-api:1.7.25")

    // AndroidX Core
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.preference:preference-ktx:1.2.1")

    // Kotlin
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-process:2.11.0")

    // Room DB
    val roomVersion = "2.8.5"
    implementation("androidx.room:room-runtime:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Google Play Billing: a key bought as a Play subscription outside Russia and India (owner, 2026-12-03:
    // «Чтобы вернуться в Гугл плей других стран кроме рф и Индии нам нужно реализовать покупку ключа через
    // встроенный биллинг Гугла»). Play takes updates only with Billing Library 8 or later since 2026-08-31.
    implementation("com.android.billingclient:billing-ktx:9.1.0")

    // WorkManager (subscription auto-update)
    // 2.11.x: WorkManager 2.12 and Navigation 2.10 need Android 7 (minSdk 24),
    // and the app still runs on Android 6 TVs.
    implementation("androidx.work:work-runtime-ktx:2.11.2")

    // The launch screen (Theme.VPN4TV.Starting): Android 12's splash screen on
    // every version from 6, held until the keys are loaded (MainActivity).
    implementation("androidx.core:core-splashscreen:1.2.0")

    // Play Core in-app update — used to force-prompt users on a stale build
    // when the corresponding release on Play Store has inAppUpdatePriority
    // set high (5). On devices without Google Play Services (SberBox, some
    // Chinese TVs, direct-APK installs) the manager gracefully returns a
    // failed Task; the checker catches that and the app starts normally.
    implementation("com.google.android.play:app-update-ktx:2.1.0")

    // Play In-App Review: the rating card after a few good days of use
    // (ReviewPrompt). Without Google Play its task fails and nothing shows.
    // Not review-ktx: its 2.0.2 refers to a Play services annotation R8 cannot find.
    implementation("com.google.android.play:review:2.0.2")

    // The home-screen widget (phones and tablets): Jetpack Glance draws it
    // as RemoteViews from Compose-style code (VpnWidget).
    implementation("androidx.glance:glance-appwidget:1.2.0")

    // Compose + TV
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.compose.runtime:runtime-livedata")
    // Phones, tablets and foldables (not the TV path): the navigation bar or
    // rail by window size (NavigationSuiteScaffold), settings in two panes on
    // a wide window (ListDetailPaneScaffold), and the window's hinge for Home.
    implementation("androidx.compose.material3:material3-adaptive-navigation-suite")
    implementation("androidx.compose.material3.adaptive:adaptive")
    implementation("androidx.compose.material3.adaptive:adaptive-layout")
    implementation("androidx.compose.material3.adaptive:adaptive-navigation")
    // TV screens: Compose for TV's components and theme (TvComponents, TvTheme).
    // tv-foundation is not used (nor needed by tv-material 1.1.0).
    implementation("androidx.tv:tv-material:1.1.0")
    // Android TV's home screen: the "Quick connect" channel (tv/QuickConnectChannel).
    implementation("androidx.tvprovider:tvprovider:1.1.0")

    // QR code generation
    implementation("com.google.zxing:core:3.5.4")

    // Baseline Profile: profileinstaller writes it for ART where Play does not
    // (sideloaded APKs, devices without Play); :baselineprofile generates it.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    "baselineProfile"(project(":baselineprofile"))


    // Debug
    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

baselineProfile {
    // One flavor: the profile goes to src/main/generated/baselineProfiles, in git,
    // and every build packs it. It is regenerated by hand (see baselineprofile/).
    mergeIntoMain = true
    saveInSrc = true
    automaticGenerationDuringBuild = false
}

// TrustTunnel's socks outbound carries UDP (ConfigGenerator). That is safe only with the
// relay of our build of the library (branch vpn4tv-udp), which serves the one socket of
// this process that opened the association. The older relay takes datagrams from any app
// on the device, around the bridge password, and nothing else would show it: libs/ is not
// in git and the Java part of both builds is the same. The same build has the library's
// pings protect their sockets through our VpnService: the app stays inside its own VPN, and
// an older library hands an unprotected ping socket on as the endpoint connection, which
// then goes into the tunnel and drops (TrustTunnel never connects in VPN mode). And since
// 5.8.1 the library keeps the connection to the server in use: TCP keepalive on HTTP/2,
// where a NAT on the way dropped an idle connection within minutes, and a health check on
// an idle HTTP/3 session, which both ends dropped after 74 s of silence. Without them the
// next request waits 7 s and fails. So the build stops on an AAR without any of these.
val checkTrustTunnelAar by tasks.registering {
    description = "Fails unless libs/trusttunnel-client.aar has the own-client UDP relay, protected pings and keepalive."
    val aar = layout.projectDirectory.file("libs/trusttunnel-client.aar")
    inputs.file(aar)
    doLast {
        // Log lines of the relay, of the ping protection and of the keepalive, in every ABI.
        val markers = mapOf(
            "UDP association bound to" to "the old UDP relay, open to every app on the device",
            "Ping socket not protected by the application's VPN" to "pings that bypass the app's VpnService",
            "Failed to turn keepalive on" to "no keepalive on the HTTP/2 connection to the server",
            "checking the session to keep it in use" to "an HTTP/3 session that dies after a minute of silence",
            "so that the endpoint keeps it" to "an HTTP/2 session the server closes after ten idle minutes",
        )
        val wanted = setOf("arm64-v8a", "armeabi-v7a")
        val found = mutableSetOf<String>()
        ZipFile(aar.asFile).use { zip ->
            for (entry in zip.entries()) {
                val abi = Regex("jni/([^/]+)/libtrusttunnel_android\\.so")
                    .matchEntire(entry.name)?.groupValues?.get(1) ?: continue
                val so = String(zip.getInputStream(entry).use { it.readBytes() }, Charsets.ISO_8859_1)
                for ((marker, problem) in markers) {
                    if (!so.contains(marker)) throw GradleException(
                        "libs/trusttunnel-client.aar ($abi) has $problem: " +
                            "rebuild it from the TrustTunnel library's vpn4tv branch")
                }
                found += abi
            }
        }
        if (!found.containsAll(wanted)) throw GradleException(
            "libs/trusttunnel-client.aar has no TrustTunnel library for ${wanted - found}")
    }
}

// The same for libbox: the configs need the core of the bridge-udp branch. An older one skips
// the dns field of the Outline and AmneziaWG bridges without a word (their servers' names then
// go to the tunnel's own DNS, a loop in bridge-only profiles), keeps UDP ASSOCIATE on and has
// no cap on UDP sessions. And since 5.4.3 the core leaves out an Outline endpoint without a key:
// an older one makes it a direct dialer past the VPN (the app drops such endpoints too). And since
// 5.8.2 the core checks the picked server for carrying data (32 KB through it) and leaves one that
// answers the delay probe and carries nothing: a path that froze after a connection's first 10 KB
// kept the app «connected» with nothing loading. And since 5.8.8 the Go runtime in it is patched.
val checkLibboxAar by tasks.registering {
    description = "Fails unless libs/libbox.aar is a core with the bridges' own DNS resolver and the Outline key guard."
    val aar = layout.projectDirectory.file("libs/libbox.aar")
    inputs.file(aar)
    doLast {
        // Log lines of the resolver and of the guard, in every ABI.
        val markers = mapOf(
            "is not a usable server" to "without the bridges' DNS resolver",
            "no key, left out" to "without the guard against an Outline endpoint with no key",
            "answers the delay probe and carries no data" to "without the data check of the picked server",
        )
        val wanted = setOf("arm64-v8a", "armeabi-v7a")
        val found = mutableSetOf<String>()
        ZipFile(aar.asFile).use { zip ->
            for (entry in zip.entries()) {
                val abi = Regex("jni/([^/]+)/libbox\\.so")
                    .matchEntire(entry.name)?.groupValues?.get(1) ?: continue
                val so = String(zip.getInputStream(entry).use { it.readBytes() }, Charsets.ISO_8859_1)
                for ((marker, problem) in markers) {
                    if (!so.contains(marker)) throw GradleException(
                        "libs/libbox.aar ($abi) is an older core, $problem: " +
                            "rebuild it from the core's bridge-udp branch")
                }
                // The Go runtime of 5.3.0-5.8.7 asked for the kernel's version when it was loaded and
                // ended the process on a part of 32-bit TVs; the one the core's tool builds with never does.
                if (so.contains("runtime.getKernelVersion")) throw GradleException(
                    "libs/libbox.aar ($abi) is built with a Go runtime that dies at start on a part of " +
                        "32-bit TVs: build it with the core's cmd/internal/build_libbox")
                found += abi
            }
        }
        if (!found.containsAll(wanted)) throw GradleException(
            "libs/libbox.aar has no core for ${wanted - found}")
    }
}
tasks.named("preBuild") { dependsOn(checkTrustTunnelAar, checkLibboxAar) }
