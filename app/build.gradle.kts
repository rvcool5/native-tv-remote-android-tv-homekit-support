plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Auto-detect GitHub owner/repo from `git remote get-url origin` for the in-app updater.
fun detectGitHubRemote(): Pair<String, String> {
    return try {
        val process = ProcessBuilder("git", "remote", "get-url", "origin")
            .directory(rootProject.projectDir)
            .redirectErrorStream(true)
            .start()
        val raw = process.inputStream.bufferedReader().use { it.readText().trim() }
        process.waitFor()
        val match = Regex("github\\.com[:/]([^/]+)/([^/]+?)(?:\\.git)?$").find(raw)
        if (match != null) {
            match.groupValues[1] to match.groupValues[2]
        } else {
            "rvcool5" to "native-tv-remote-android-tv-homekit-support"
        }
    } catch (_: Throwable) {
        "rvcool5" to "native-tv-remote-android-tv-homekit-support"
    }
}

val (githubOwner, githubRepo) = detectGitHubRemote()

android {
    namespace = "com.homekit.tvbridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.homekit.tvbridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.0.3"
        buildConfigField("String", "GITHUB_OWNER", "\"$githubOwner\"")
        buildConfigField("String", "GITHUB_REPO", "\"$githubRepo\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sign release builds with debug keystore so APKs are immediately installable
            // and upgrade in-place seamlessly over v1.0.0/v1.0.1 debug-signed installs.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    flavorDimensions += "mode"
    productFlavors {
        create("sony") {
            dimension = "mode"
            buildConfigField("boolean", "UNIVERSAL_MODE", "false")
            resValue("string", "app_name", "NativeTV Remote")
            resValue("string", "app_subtitle", "Remote for Apple Devices Users • Sony Bravia Edition")
            versionNameSuffix = "-sony"
        }
        create("universal") {
            dimension = "mode"
            buildConfigField("boolean", "UNIVERSAL_MODE", "true")
            resValue("string", "app_name", "NativeTV Remote")
            resValue("string", "app_subtitle", "Remote for Apple Devices Users")
            versionNameSuffix = "-universal"
        }
    }

    applicationVariants.all {
        val variant = this
        val flavor = variant.flavorName
        val ver = variant.versionName.substringBefore('-')
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            output.outputFileName = "NativeTVRemote-$flavor-v$ver.apk"
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/LICENSE.md",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/NOTICE.md",
                "META-INF/notice.txt",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // HomeKit Accessory Protocol (Java-HAP) + JmDNS
    // Exclude duplicate API/Curve25519 artifacts already bundled inside
    // org.glassfish:javax.json and net.vrallev.ecc:ecc-25519-java.
    implementation("io.github.hap-java:hap:2.0.7") {
        exclude(group = "org.zeromq", module = "curve25519-java")
        exclude(group = "javax.json", module = "javax.json-api")
    }
    implementation("org.jmdns:jmdns:3.5.9")

    // HTTP client for local Sony Bravia IP Control POST requests & GitHub release updates
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // QR code generation for scannable X-HM:// HomeKit setup payloads
    implementation("com.google.zxing:core:3.5.3")
}
