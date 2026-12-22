plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.homekit.tvbridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.homekit.tvbridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
            resValue("string", "app_name", "HomeKit TV Bridge (Sony)")
            versionNameSuffix = "-sony"
        }
        create("universal") {
            dimension = "mode"
            buildConfigField("boolean", "UNIVERSAL_MODE", "true")
            resValue("string", "app_name", "HomeKit TV Bridge")
            versionNameSuffix = "-universal"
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

    // HTTP client for local Sony Bravia IP Control POST requests
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
