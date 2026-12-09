package com.example.ApI.util

import java.io.File

/**
 * A file's identity on disk, to tell whether it changed without reading it. Every write of a
 * synced file replaces it ([AtomicFiles]), so a written file gets a new stamp: a new file key
 * (inode) where java.nio.file exists, and a new modification time.
 */
data class FileStamp(val key: Any?, val modified: Long, val size: Long) {
    companion object {
        /** java.nio.file only exists on Android API 26+ (always on the JVM). */
        private val NIO_FILES: Boolean = try {
            Class.forName("java.nio.file.Files")
            true
        } catch (e: Throwable) {
            false
        }

        /** The stamp of [file] (null: there is no such file). */
        fun of(file: File): FileStamp? {
            if (NIO_FILES) {
                try {
                    val attrs = java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
                    if (!attrs.isRegularFile) return null
                    return FileStamp(attrs.fileKey(), attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS), attrs.size())
                } catch (e: java.nio.file.NoSuchFileException) {
                    return null
                } catch (e: Throwable) {
                    // incomplete java.nio.file (old Android): the plain stamp below
                }
            }
            if (!file.isFile) return null
            return FileStamp(null, file.lastModified(), file.length())
        }
    }
}
