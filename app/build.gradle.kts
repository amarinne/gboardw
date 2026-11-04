import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

val sourceHash = MessageDigest.getInstance("SHA-256")
listOf("app/src", "core", "third_party/vikey").forEach { path ->
    rootProject.file(path).walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { file ->
        sourceHash.update(file.relativeTo(rootProject.projectDir).path.toByteArray())
        sourceHash.update(file.readBytes())
    }
}
listOf("engine_jni.cpp", "build-native.sh", "scripts/verify-engine.py", "app/build.gradle.kts",
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
    "gradle/wrapper/gradle-wrapper.properties").forEach { sourceHash.update(rootProject.file(it).readBytes()) }
val buildId = sourceHash.digest().joinToString("") { "%02x".format(it) }
val keystoreFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}
val nativeOutput = rootProject.layout.buildDirectory.dir("native")

android {
    namespace = "com.ez.gboardw.hook"
    compileSdk = 36
    ndkVersion = "27.0.12077973"
    defaultConfig {
        applicationId = "com.ez.gboardw"
        minSdk = 31
        targetSdk = 36
        versionCode = 10
        versionName = "0.2.0"
        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    signingConfigs {
        create("release") {
            if (keystoreFile.exists()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets.getByName("main") {
        java.srcDir("../core")
        jniLibs.srcDir(nativeOutput)
    }
}

val buildVikeyNative by tasks.registering(Exec::class) {
    inputs.dir(rootProject.file("third_party/vikey"))
    inputs.files(rootProject.file("engine_jni.cpp"), rootProject.file("build-native.sh"),
        rootProject.file("scripts/verify-engine.py"))
    outputs.dir(nativeOutput)
    commandLine("bash", rootProject.file("build-native.sh"), rootProject.file("third_party/vikey"),
        File(android.sdkDirectory, "ndk/${android.ndkVersion}"), nativeOutput.get().asFile)
}
tasks.named("preBuild").configure { dependsOn(buildVikeyNative) }
tasks.matching { it.name == "validateSigningRelease" }.configureEach {
    doFirst { check(keystoreFile.isFile) { "Release builds require the original GboardW keystore.properties" } }
}

dependencies {
    implementation("org.luckypray:dexkit:2.2.0")
    compileOnly("de.robv.android.xposed:api:82")
    testImplementation("junit:junit:4.13.2")
}
tasks.withType<Test>().configureEach {
    providers.environmentVariable("GBOARDW_JNI_DIR").orNull?.let {
        jvmArgs("-Djava.library.path=$it", "-Xcheck:jni")
    }
}
