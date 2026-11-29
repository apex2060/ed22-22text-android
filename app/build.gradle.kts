plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val hasReleaseKey = System.getenv("ED22_KEYSTORE") != null
val modelFile = file("src/main/assets/nsfw_mobilenet_v2_224.tflite")

android {
    namespace = "org.ed22.text22"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.ed22.text22"
        minSdk = 26
        targetSdk = 35
        // CI sets these (versionCode = workflow run number); local builds use 1 / "<base>.0-local".
        versionCode = System.getenv("TEXT22_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("TEXT22_VERSION_NAME") ?: "${project.property("text22.versionBase")}.0-local"
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKey) {
                storeFile = file(System.getenv("ED22_KEYSTORE"))
                storePassword = System.getenv("ED22_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ED22_KEY_ALIAS")
                keyPassword = System.getenv("ED22_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (hasReleaseKey) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    androidResources { noCompress += "tflite" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    testImplementation("junit:junit:4.13.2")
}

tasks.configureEach {
    if (name == "preReleaseBuild") doFirst {
        if (!modelFile.exists() && !project.hasProperty("allowNoModel"))
            throw GradleException("Missing ${modelFile.name}. Run scripts/fetch_model.sh (see README) or pass -PallowNoModel.")
    }
}
