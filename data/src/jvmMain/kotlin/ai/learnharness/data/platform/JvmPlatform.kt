package ai.learnharness.data.platform

import ai.learnharness.core.ports.AuthStore
import ai.learnharness.data.LearnHarnessStores
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.db.createJvmDatabase
import ai.learnharness.data.filestore.FileStore
import java.io.File

/**
 * JVM composition of the storage platform primitives: an app-private data
 * directory plus a plaintext auth file (see [JvmAuthStore]). Used by the
 * desktop/test target; Android builds use [AndroidPlatform].
 */
class JvmPlatform(rootDir: File = defaultRoot()) {
    val files: FileStore = JavaFileStore(rootDir)

    val authStore: AuthStore by lazy { JvmAuthStore(files) }

    val database: LearnHarnessDatabase by lazy {
        val dbFile = File(rootDir, DATABASE_NAME)
        dbFile.parentFile?.mkdirs()
        createJvmDatabase(dbFile.absolutePath)
    }

    val stores: LearnHarnessStores by lazy { LearnHarnessStores(database, files, authStore) }

    companion object {
        private const val DATABASE_NAME = "learnharness.db"

        fun defaultRoot(): File = File(System.getProperty("user.home"), ".learnharness")
    }
}
