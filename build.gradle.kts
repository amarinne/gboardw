plugins {
 id("com.android.application") version "8.10.1" apply false
 kotlin("android") version "2.2.10" apply false
}
providers.environmentVariable("GBOARDW_BUILD_ROOT").orNull?.let { output ->
    allprojects { layout.buildDirectory.set(file("$output/${project.name}")) }
}
