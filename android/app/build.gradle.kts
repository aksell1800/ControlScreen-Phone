plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.remote.hp"
    compileSdk = 34
    defaultConfig { applicationId = "com.remote.hp"; minSdk = 26; targetSdk = 34; versionCode = 2; versionName = "2.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
}
