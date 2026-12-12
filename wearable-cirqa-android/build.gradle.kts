plugins { id("com.android.library") }

android {
    namespace = "de.pulselibre.wearable.cirqa.android"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":wearable-android"))
    implementation(project(":wearable-cirqa"))
    implementation(project(":wearable-core"))
    testImplementation("junit:junit:4.13.2")
}
