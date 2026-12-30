import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

val upstreamDir = file("src/main/cpp/vikey")
val verifyVikeyUpstream by tasks.registering {
    inputs.dir(upstreamDir)
    val stamp = layout.buildDirectory.file("vikey-upstream.verified")
    outputs.file(stamp)
    doLast {
        val upstreamPin = JsonSlurper().parse(File(upstreamDir, "UPSTREAM.json")) as Map<*, *>
        check(upstreamPin["revision"] == "a2df74f1c44a7f9c0aafbf8541cf473002780946")
        val pinnedFiles = upstreamPin["files"] as Map<*, *>
        check(upstreamDir.walkTopDown().filter { it.isFile }.map { it.relativeTo(upstreamDir).path }.toSet()
            == pinnedFiles.keys + "UPSTREAM.json")
        pinnedFiles.forEach { (path, expected) ->
            val digest = MessageDigest.getInstance("SHA-256").digest(File(upstreamDir, path.toString()).readBytes())
            check(digest.joinToString("") { "%02x".format(it) } == expected) { "Vikey source changed: $path" }
        }
        stamp.get().asFile.apply { parentFile.mkdirs(); writeText(upstreamPin["revision"].toString() + "\n") }
    }
}

val sourceHash = MessageDigest.getInstance("SHA-256")
rootProject.file("app/src/main").walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { file ->
    sourceHash.update(file.relativeTo(rootProject.projectDir).path.toByteArray())
    sourceHash.update(file.readBytes())
}
listOf("app/build.gradle.kts", "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
    "gradle/wrapper/gradle-wrapper.properties").forEach { sourceHash.update(rootProject.file(it).readBytes()) }
val buildId = sourceHash.digest().joinToString("") { "%02x".format(it) }
val keystoreFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}
val nativeOutput = layout.buildDirectory.dir("native")

android {
    namespace = "com.ez.gboardw.hook"
    compileSdk = 36
    ndkVersion = "27.0.12077973"
    defaultConfig {
        applicationId = "com.ez.gboardw"
        minSdk = 31
        targetSdk = 36
        versionCode = 26
        versionName = "0.9.2"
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
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets.getByName("main") {
        jniLibs.srcDir(nativeOutput)
    }
}

val vnTablesGenDir = layout.buildDirectory.dir("generated/vn-tables")
val generateVnTables by tasks.registering {
    dependsOn(verifyVikeyUpstream)
    inputs.dir(upstreamDir)
    inputs.file(file("src/main/cpp/gen_vn_tables.cpp"))
    inputs.file(file("src/main/cpp/engine-sources.txt"))
    outputs.file(vnTablesGenDir.map { it.file("vn_tables_gen.h") })
    doLast {
        val genDir = vnTablesGenDir.get().asFile.apply { mkdirs() }
        val engine = File(upstreamDir, "Engine")
        val sources = file("src/main/cpp/engine-sources.txt").readLines().map { File(engine, it) }
        val genBin = File(genDir, "gen_vn_tables")
        val genHeader = File(genDir, "vn_tables_gen.h")
        project.exec {
            commandLine(
                listOf("g++", "-std=c++17", "-O2", "-I$engine", "-I${File(engine, "platforms")}",
                    file("src/main/cpp/gen_vn_tables.cpp")) + sources + listOf("-o", genBin)
            )
        }
        project.exec {
            commandLine(genBin, genHeader)
        }
    }
}

val buildVikeyNative by tasks.registering(Exec::class) {
    dependsOn(verifyVikeyUpstream, generateVnTables)
    inputs.dir(file("src/main/cpp"))
    inputs.file(vnTablesGenDir.map { it.file("vn_tables_gen.h") })
    outputs.dir(nativeOutput)
    commandLine("bash", file("src/main/cpp/build.sh"),
        File(android.sdkDirectory, "ndk/${android.ndkVersion}"),
        nativeOutput.get().asFile,
        vnTablesGenDir.get().asFile)
}
tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("JniLibFolders")
}.configureEach {
    dependsOn(buildVikeyNative)
}
tasks.matching { it.name == "validateSigningRelease" }.configureEach {
    doFirst { check(keystoreFile.isFile) { "Release builds require the original GboardW keystore.properties" } }
}

val hostNativeOutput = layout.buildDirectory.dir("host-native")
val buildHostNative by tasks.registering {
    dependsOn(verifyVikeyUpstream, generateVnTables)
    inputs.dir(file("src/main/cpp"))
    inputs.file(vnTablesGenDir.map { it.file("vn_tables_gen.h") })
    inputs.file(file("src/test/cpp/driver.cpp"))
    outputs.files(hostNativeOutput.map { it.file("libvikey.so") }, hostNativeOutput.map { it.file("driver") })
    doLast {
        val output = hostNativeOutput.get().asFile.apply { mkdirs() }
        val genDir = vnTablesGenDir.get().asFile
        val engine = File(upstreamDir, "Engine")
        val sources = file("src/main/cpp/engine-sources.txt").readLines().map { File(engine, it) }
        val common = listOf("g++", "-std=c++17", "-O2", "-I$engine", "-I${File(engine, "platforms")}")
        val java = File(System.getProperty("java.home"))
        project.exec {
            commandLine(common + listOf("-I$genDir", "-fPIC", "-shared", "-I${File(java, "include")}",
                "-I${File(java, "include/linux")}", file("src/main/cpp/engine_jni.cpp")) + sources +
                listOf("-o", File(output, "libvikey.so")))
        }
        project.exec {
            commandLine(common + listOf(file("src/test/cpp/driver.cpp"), File(engine, "Engine.cpp")) + sources +
                listOf("-o", File(output, "driver")))
        }
    }
}

dependencies {
    implementation("org.luckypray:dexkit:2.2.0")
    compileOnly("io.github.libxposed:api:102.0.0")
    testImplementation("junit:junit:4.13.2")
}
val verifyPublicTree by tasks.registering(Exec::class) {
    inputs.file(file("src/test/python/verify_tree.py"))
    inputs.file(rootProject.file("README.md"))
    inputs.file(file("build.gradle.kts"))
    inputs.file(file("src/main/resources/META-INF/xposed/module.prop"))
    inputs.file(file("src/main/resources/META-INF/xposed/java_init.list"))
    inputs.file(file("src/main/resources/META-INF/xposed/scope.list"))
    inputs.file(file("src/test/python/verify_package.py"))
    commandLine(
        providers.environmentVariable("PYTHON").orElse("python3").get(),
        file("src/test/python/verify_tree.py"),
        rootProject.projectDir,
    )
}
tasks.named("check").configure { dependsOn(verifyPublicTree) }

tasks.withType<Test>().configureEach {
    dependsOn(buildHostNative, verifyPublicTree)
    jvmArgs("-Djava.library.path=${hostNativeOutput.get().asFile}", "-Xcheck:jni")
    inputs.file(file("src/test/python/parity.py"))
    doLast {
        project.exec {
            environment("JAVA_HOME", System.getProperty("java.home"))
            commandLine(providers.environmentVariable("PYTHON").orElse("python3").get(),
                file("src/test/python/parity.py"), hostNativeOutput.get().asFile, classpath.asPath)
        }
    }
}
