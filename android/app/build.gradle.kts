plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }

android {
    namespace = "dev.localshare"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.localshare"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    sourceSets.getByName("main").java.setSrcDirs(emptyList<String>())
    sourceSets.getByName("main").kotlin.setSrcDirs(listOf("src/main/kotlin"))
    sourceSets.getByName("main").assets.setSrcDirs(listOf(rootProject.file("shared")))
    sourceSets.getByName("test").java.setSrcDirs(emptyList<String>())
    sourceSets.getByName("test").kotlin.setSrcDirs(emptyList<String>())
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    signingConfigs {
        create("production") {
            val path = System.getenv("LOCALSHARE_KEYSTORE")
            if (path != null) {
                storeFile = file(path)
                storePassword = System.getenv("LOCALSHARE_STORE_PASSWORD")
                keyAlias = System.getenv("LOCALSHARE_KEY_ALIAS")
                keyPassword = System.getenv("LOCALSHARE_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (System.getenv("LOCALSHARE_KEYSTORE") != null) signingConfig = signingConfigs.getByName("production")
        }
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    packaging { resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1") }
}

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2025.08.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
