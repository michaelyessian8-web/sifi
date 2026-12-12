plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val receiverApk = rootProject.layout.projectDirectory.file(
    "receiver/build/outputs/apk/debug/receiver-debug.apk",
)
val receiverApkAssets = layout.buildDirectory.dir("generated/receiverApk")
val copyReceiverApk = tasks.register<Copy>("copyReceiverApk") {
    dependsOn(":receiver:assembleDebug")
    from(receiverApk)
    into(receiverApkAssets)
    rename { "sifi-receiver-debug.apk" }
}

android {
    namespace = "com.sifirepeater"
    compileSdk = 35

    sourceSets.getByName("main").assets.srcDir(receiverApkAssets)

    defaultConfig {
        applicationId = "com.sifirepeater"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.named("preBuild").configure {
    dependsOn(copyReceiverApk)
}
tasks.matching { it.name == "mergeDebugAssets" }.configureEach {
    dependsOn(copyReceiverApk)
}
