package de.pulselibre

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QueueDirectorySyncTest {
    @Test fun privateDirectoryCanBeSyncedAfterAtomicRename() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "dirsync")
        try {
            val source = Files.createTempFile(root, "source", ".tmp")
            Files.write(source, byteArrayOf(1))
            FileChannel.open(source, StandardOpenOption.WRITE).use { it.force(true) }
            Files.move(source, root.resolve("target"), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            FileChannel.open(root, StandardOpenOption.READ).use { it.force(true) }
        } finally { root.toFile().deleteRecursively() }
    }
}
