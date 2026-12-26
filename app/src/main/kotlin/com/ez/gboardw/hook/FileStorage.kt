package com.ez.gboardw.hook

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

internal fun fileSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun atomicReplace(temp: File, target: File) {
    try {
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

internal fun atomicProperties(file: File, properties: Properties) {
    val parent = file.absoluteFile.parentFile!!
    parent.mkdirs()
    val temp = Files.createTempFile(parent.toPath(), "${file.name}.", ".new").toFile()
    try {
        FileOutputStream(temp).use { properties.store(it, null); it.fd.sync() }
        atomicReplace(temp, file)
    } catch (error: Throwable) {
        runCatching { temp.delete() }
        throw error
    }
}
