package ai.learnharness.data.platform

import android.content.Context
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.data.LearnHarnessStores
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.db.createAndroidDatabase
import ai.learnharness.data.filestore.FileStore
import java.io.File

/**
 * Android composition of the storage platform primitives:
 *  - data files under the app-private files dir (`filesDir/learnharness`),
 *  - the database in the standard databases dir,
 *  - credentials behind AndroidAuthStore (Keystore-encrypted prefs).
 */
class AndroidPlatform(context: Context) {
    private val appContext = context.applicationContext

    private val dataDir: File = File(appContext.filesDir, DATA_DIR_NAME).apply { mkdirs() }

    val files: FileStore = JavaFileStore(dataDir)

    val authStore: AuthStore by lazy { AndroidAuthStore(appContext) }

    val database: LearnHarnessDatabase by lazy {
        val dbFile = appContext.getDatabasePath(DATABASE_NAME)
        dbFile.parentFile?.mkdirs()
        createAndroidDatabase(appContext, dbFile.absolutePath)
    }

    val stores: LearnHarnessStores by lazy { LearnHarnessStores(database, files, authStore) }

    private companion object {
        const val DATA_DIR_NAME = "learnharness"
        const val DATABASE_NAME = "learnharness.db"
    }
}
