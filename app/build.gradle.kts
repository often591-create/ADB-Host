plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.often591.adbhost"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.often591.adbhost"
        minSdk = 24
        targetSdk = 34
        versionCode = 3
        versionName = "1.2"
    }

    // 固定签名：密钥由 GitHub Secrets（SIGNING_KEY）在打包时还原成 adbhost.jks，不放在仓库里
    val ks = file("adbhost.jks")
    if (ks.exists()) {
        signingConfigs {
            create("fixed") {
                storeFile = ks
                storePassword = "adbhost123"
                keyAlias = "adbhost"
                keyPassword = "adbhost123"
            }
        }
        buildTypes {
            getByName("debug") { signingConfig = signingConfigs.getByName("fixed") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

dependencies {
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
}
