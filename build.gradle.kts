plugins {
 id("com.android.application") version "8.10.1" apply false
 kotlin("android") version "2.2.10" apply false
}
allprojects {
    val output = providers.environmentVariable("GBOARDW_BUILD_ROOT").orNull
        ?: error("Set GBOARDW_BUILD_ROOT to a disposable build directory")
    layout.buildDirectory.set(file("$output/${project.name}"))
}
