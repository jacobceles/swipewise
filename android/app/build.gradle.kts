import java.util.Properties
import java.io.File
import java.io.FileInputStream
import java.net.URI
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    // START: FlutterFire Configuration
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
    // END: FlutterFire Configuration
    // The Flutter Gradle Plugin must be applied after the Android plugin.
    id("dev.flutter.flutter-gradle-plugin")
}

// Release signing is driven by a `key.properties` kept outside the repo, in ~/.secrets/swipewise/
// (SWIPEWISE_SECRETS_DIR overrides the folder), that points at the
// org upload keystore (see docs/setup.md). When it's absent, a release build FAILS unless
// `-PallowDebugReleaseSigning=true` is passed (CI gates, OSS contributors), in which case
// it is signed with the debug key. Never a silent fallback: a debug-signed release that
// looks fine is exactly the artifact that must not reach the Play Store.
val keystoreProperties = Properties()
val secretsDir = File(System.getenv("SWIPEWISE_SECRETS_DIR") ?: "${System.getProperty("user.home")}/.secrets/swipewise")
val keystorePropertiesFile = secretsDir.resolve("key.properties")
val hasReleaseKeystore = keystorePropertiesFile.exists()
if (hasReleaseKeystore) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

// The native worker must not trust an origin supplied solely by a Dart caller.
// This is the same committed public configuration used for the Flutter build.
val diagnosticsOrigin: String = run {
    val keysFile = rootProject.file("../keys.free.json")
    try {
        val config = JsonSlurper().parse(keysFile) as Map<*, *>
        val raw = config["R2_BASE_URL"] as? String
            ?: throw IllegalStateException("R2_BASE_URL missing or not a string")
        val uri = URI(raw)
        if (uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null &&
            (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
            raw.matches(Regex("https://[a-z0-9.-]+(?::[0-9]+)?/?"))
        ) raw.removeSuffix("/")
        else throw IllegalStateException("R2_BASE_URL must be a bare https origin, got '$raw'")
    } catch (e: Exception) {
        throw GradleException("Cannot derive diagnostics origin from $keysFile: ${e.message}", e)
    }
}

android {
    namespace = "com.appsoflife.swipewise"
    // Pinned ahead of `flutter.compileSdkVersion` (36) because
    // permission_handler_android 14 compiles against 37 and Gradle refuses to
    // build a plugin against a higher SDK than the app.
    //
    // The minor is not decoration. From API 36 on, platforms ship as minor
    // versions — the SDK has `android-37.0` to `android-37.2`, and no plain
    // `android-37` exists at all — so `compileSdk = 37` alone resolves to
    // nothing. AGP had to move to 8.13 to understand this split.
    compileSdk = 37
    compileSdkMinor = 2
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Required by flutter_local_notifications (payment-due reminders): it uses
        // java.time on the Android side, so the build fails with an AAR-metadata error
        // without desugaring. See the coreLibraryDesugaring dependency below — both
        // halves are needed; enabling the flag alone leaves the dependency unresolved.
        isCoreLibraryDesugaringEnabled = true
    }

    // AGP 9 flipped `android.defaults.buildfeatures.resvalues` from true to
    // false, so resValue() is off unless a module asks for it. The debug build
    // type below uses it for the "SwipeWiseDev" launcher label; without this
    // the dev build silently takes the production app_name from strings.xml.
    buildFeatures {
        resValues = true
        // GeofencePlugin gates its debug-only test notification on BuildConfig.DEBUG.
        buildConfig = true
    }

    defaultConfig {
        resValue("string", "diagnostics_expected_origin", diagnosticsOrigin)
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "com.appsoflife.swipewise"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = flutter.minSdkVersion
        targetSdk = 37
        versionCode = flutter.versionCode
        versionName = flutter.versionName
        // Custom framework Instrumentation: no new test dependency or shipping API.
        testInstrumentationRunner = "com.appsoflife.swipewise.GeofenceSmokeInstrumentation"
    }

    // There is deliberately NO free/pro product flavor.
    //
    // Pro is sold as an in-app subscription, which means one app on Play whose
    // features unlock at runtime — nobody subscribes in app A and installs app
    // B. So both tiers ship in one binary and the tier is decided while the app
    // runs (`proEntitlementProvider`), not while it compiles. An earlier
    // revision used flavors to keep Pro code out of the free APK entirely;
    // that is incompatible with subscriptions, and bought little anyway now
    // that the whole app is open source.
    //
    // What still must never ship is the *credentials*, and those come from
    // `--dart-define-from-file`, not from Gradle. `tool/verify_release_apk.py`
    // is the gate that proves it.
    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
            }
        }
    }

    buildTypes {
        debug {
            // Distinct applicationId so a locally-installed dev build coexists
            // on-device with the Play (internal-testing) build, which keeps the
            // un-suffixed `com.appsoflife.swipewise`. `flutter run` and the
            // VS Code "debug" launch config install `com.appsoflife.swipewise.dev`
            // with its own sandbox + SQLite db, side by side with the tester build.
            applicationIdSuffix = ".dev"
            // Different launcher label so dev and prod are distinguishable on-device.
            resValue("string", "app_name", "SwipeWiseDev")
        }
        release {
            // Real upload key when key.properties is present. Otherwise the build fails
            // (see the guard below) unless -PallowDebugReleaseSigning=true opts in to the
            // debug key. See docs/setup.md (Release signing).
            signingConfig = signingConfigs.getByName(if (hasReleaseKeystore) "release" else "debug")
            // R8 minification + obfuscation (Play flags DEX obfuscation below 25%). When AGP 9
            // first turned this on by default, with no keep rules, R8 stripped the
            // Room-generated constructor WorkManager instantiates reflectively and every
            // release crashed on launch:
            //   Caused by: NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init> []
            // proguard-rules.pro keeps everything that is loaded by name. ⚠️ Any change here
            // needs an on-device launch of a Play-signed build — the crash only shows in release.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Deliberately OFF: flutter_local_notifications resolves notification icons by
            // NAME (getIdentifier), so resource shrinking could delete them. Not needed for
            // the obfuscation score either.
            isShrinkResources = false
        }
    }
    if (providers.gradleProperty("qualificationFixture").orNull == "true") {
        // Opt-in debug fixture only; ordinary debug/release manifests stay unchanged.
        sourceSets.getByName("debug").manifest.srcFile("../../tool/geofence_qualification/fixture/AndroidManifest.xml")
        signingConfigs.getByName("debug") {
            storeFile = file(providers.gradleProperty("qualificationKeystore").get())
            storePassword = "android"
            keyAlias = "qualification"
            keyPassword = "android"
        }
    }
}

if (!hasReleaseKeystore &&
    providers.gradleProperty("allowDebugReleaseSigning").orNull != "true"
) {
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project && it.name.matches(Regex("(assemble|bundle|package).*Release")) }) {
            throw GradleException(
                "Release build requested but $keystorePropertiesFile is missing, so it would be " +
                    "signed with the DEBUG key. Provide key.properties there (docs/setup.md), or pass " +
                    "-PallowDebugReleaseSigning=true for a non-publishable build (CI gates)."
            )
        }
    }
}

flutter {
    source = "../.."
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-common")
    implementation("com.google.firebase:firebase-appcheck")
    implementation("com.google.firebase:firebase-appcheck-playintegrity")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.google.android.gms:play-services-location:21.4.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // Backports java.time etc. to the minSdk. Paired with isCoreLibraryDesugaringEnabled
    // above; flutter_local_notifications declares this requirement in its AAR metadata.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    // JVM unit tests for the pure walk-in decisions (Walkin.kt): ./gradlew :app:testDebugUnitTest
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}
