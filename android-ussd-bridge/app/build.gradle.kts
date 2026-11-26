plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ci.motrans.ussdbridge"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
    }

    // Deux APK du meme code : cabine (USSD/SMS) et wave (lecture Wave Business seule).
    flavorDimensions += "role"
    productFlavors {
        create("cabine") {
            dimension = "role"
            applicationId = "ci.motrans.ussdbridge"
        }
        create("wave") {
            dimension = "role"
            applicationId = "ci.motrans.ussdbridge.wave"
            versionNameSuffix = "-wave"
        }
    }

    buildTypes {
        debug {
            // Banc d'essai : pas d'URL en dur, a saisir dans l'appli.
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"\"")
        }
        release {
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"https://motrans-api.vercel.app\"")
            // Pas de cle release : signature debug (installable, non publiable sur le Play Store).
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    testImplementation("junit:junit:4.13.2")
    // org.json de l'Android SDK est vide dans les tests unitaires : vraie implementation.
    testImplementation("org.json:json:20240303")
}
