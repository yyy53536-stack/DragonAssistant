import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.dragon.assistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.dragon.assistant"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("DRAGON_VERSION_CODE")?.toIntOrNull() ?: 14)
        versionName = "3.0"
    }

    signingConfigs {
        create("persistent") {
            val b64 = System.getenv("DRAGON_KEYSTORE_B64")
            if (!b64.isNullOrBlank()) {
                runCatching {
                    val clean = b64.replace("\s".toRegex(), "")
                    val bytes = Base64.getDecoder().decode(clean)
                    val ksFile = layout.buildDirectory.file("keystore/dragon.jks").get().asFile
                    ksFile.parentFile.mkdirs()
                    ksFile.writeBytes(bytes)
                    storeFile = ksFile
                    storePassword = System.getenv("DRAGON_STORE_PASS")
                    keyAlias = System.getenv("DRAGON_KEY_ALIAS")
                    keyPassword = System.getenv("DRAGON_KEY_PASS")
                }
            }
        }
    }

    buildTypes {
        debug {
        }
        release {
            isMinifyEnabled = false
            val p = signingConfigs.getByName("persistent")
            if (p.storeFile != null) signingConfig = p
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
