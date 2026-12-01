plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.lifeatlas.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.lifeatlas.app.newhost"
        minSdk = 31
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 36
        versionCode = providers.gradleProperty("atlasVersionCode").orElse("42").get().toInt()
        versionName = providers.gradleProperty("atlasVersionName").orElse("0.4.10").get()
        buildConfigField("String", "UPDATE_REPO", "\"Azi599/LifeAtlas\"")
        manifestPlaceholders["appLabel"] = "Life Atlas"
    }
    signingConfigs {
        getByName("debug") {
            val lockedKeystore = file("D:/ai-projects/LifeAtlas/signing/atlas-local-signing.keystore")
            if (lockedKeystore.exists()) {
                storeFile = lockedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".test"
            manifestPlaceholders["appLabel"] = "Life Atlas"
        }
        getByName("release") {
            applicationIdSuffix = ".test"
            manifestPlaceholders["appLabel"] = "Life Atlas"
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    flavorDimensions += "distribution"
    productFlavors {
        create("standalone") {dimension="distribution";buildConfigField("String","CHANNEL","\"standalone\"")}
        create("play") {dimension="distribution";buildConfigField("String","CHANNEL","\"play\"")}
    }
    buildFeatures { compose = true; buildConfig = true }
    lint { checkReleaseBuilds = false }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.01.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    implementation(platform("androidx.compose:compose-bom:2025.01.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
}
