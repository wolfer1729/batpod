plugins {
    id("com.android.application")
}

android {
    namespace = "com.batpod.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.batpod.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with this PC's debug key so it installs straight from a download.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The screen is the same page as the web app: copy it into the APK's assets before each build.
val syncWeb by tasks.registering(Sync::class) {
    from(rootProject.file("..")) {
        include("index.html", "app.js", "protocol.js", "heading.js", "icons/**")
    }
    into(layout.projectDirectory.dir("src/main/assets/web"))
}
tasks.named("preBuild") { dependsOn(syncWeb) }
