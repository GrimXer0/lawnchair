package app.lawnchair.modepresets

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.sqlite.db.SupportSQLiteDatabase
import app.lawnchair.LawnchairLauncher
import app.lawnchair.LawnchairProto
import app.lawnchair.backup.LawnchairBackup
import app.lawnchair.data.AppDatabase
import app.lawnchair.preferences2.PreferenceManager2
import com.android.launcher3.InvariantDeviceProfile
import com.android.launcher3.LauncherAppState
import com.android.launcher3.LauncherFiles
import com.android.launcher3.model.DeviceGridState
import com.android.launcher3.model.ModelDbController
import com.android.launcher3.provider.RestoreDbTask
import com.android.launcher3.util.Executors
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class TypedPrefEntry(
    val type: String,
    val value: String = "",
    val stringSet: List<String> = emptyList(),
)

/**
 * Persists Mode Presets configuration and full Lawnchair snapshots (layout DB, shared prefs,
 * Room preferences DB, DataStore preferences, grid state, and optional wallpaper) in a dedicated
 * directory (`files/mode_presets/`) isolated from the backed-up preference and database files.
 *
 * Supports **hot in-process switching** (updating SharedPreferences, DataStore, Room tables,
 * and LauncherModel's SQLite DB in-memory without killing the process or flashing black).
 */
class ModePresetStorage(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val rootDir: File
        get() = File(context.filesDir, ROOT_DIR_NAME).apply { mkdirs() }

    private val configFile: File
        get() = File(rootDir, CONFIG_FILE_NAME)

    private val presetsDir: File
        get() = File(rootDir, PRESETS_DIR_NAME).apply { mkdirs() }

    fun presetDir(presetId: String): File = File(presetsDir, presetId)

    fun hasSnapshot(presetId: String): Boolean {
        val dir = presetDir(presetId)
        return dir.isDirectory && (
            File(dir, LAUNCHER_DB_FILE).exists() ||
                File(dir, SHARED_PREFS_JSON_FILE).exists() ||
                File(dir, DATASTORE_JSON_FILE).exists() ||
                File(dir, PREFS_XML_FILE).exists() ||
                File(dir, DATASTORE_FILE).exists()
            )
    }

    fun loadConfig(): ModePresetsConfig {
        val file = configFile
        if (!file.exists()) {
            return ModePresetsConfig()
        }
        return try {
            val loaded = json.decodeFromString<ModePresetsConfig>(file.readText())
            ensureDefaultPreset(loaded)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read mode presets config, resetting to defaults", t)
            ModePresetsConfig()
        }
    }

    fun saveConfig(config: ModePresetsConfig) {
        val normalized = ensureDefaultPreset(config)
        val tmpFile = File(rootDir, "$CONFIG_FILE_NAME.tmp")
        tmpFile.writeText(json.encodeToString(normalized))
        if (!tmpFile.renameTo(configFile)) {
            tmpFile.copyTo(configFile, overwrite = true)
            tmpFile.delete()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun snapshotCurrentState(preset: ModePreset) = withContext(Dispatchers.IO) {
        // Flush Room WAL so `databases/preferences` is self-contained.
        try {
            AppDatabase.INSTANCE.get(context).checkpoint()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to checkpoint AppDatabase before snapshot", t)
        }

        // Flush LauncherModel SQLite WAL on MODEL_EXECUTOR.
        runOnModelExecutor {
            try {
                val db = LauncherAppState.INSTANCE.get(context).model.modelDbController.db
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)?.close()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to checkpoint launcher DB before snapshot", t)
            }
        }

        val targetDir = presetDir(preset.id)
        val tmpDir = File(presetsDir, "${preset.id}.tmp")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        try {
            val idp = InvariantDeviceProfile.INSTANCE.get(context)
            copyIfExists(context.getDatabasePath(idp.dbFile), File(tmpDir, LAUNCHER_DB_FILE))
            copyIfExists(sharedPrefsFile(), File(tmpDir, PREFS_XML_FILE))
            copyIfExists(context.getDatabasePath(PREFS_DB_NAME), File(tmpDir, PREFS_DB_FILE))
            copyIfExists(dataStoreFile(), File(tmpDir, DATASTORE_FILE))

            // Save typed JSON snapshots for zero-restart hot switching.
            snapshotSharedPrefsJson(File(tmpDir, SHARED_PREFS_JSON_FILE))
            snapshotDataStoreJson(File(tmpDir, DATASTORE_JSON_FILE))

            val gridState = DeviceGridState(idp).toProtoMessage()
            File(tmpDir, GRID_STATE_FILE).writeBytes(gridState.toByteArray())

            if (preset.includeWallpaper) {
                val savedWallpaper = captureWallpaper(File(tmpDir, WALLPAPER_FILE))
                if (!savedWallpaper) {
                    copyIfExists(File(targetDir, WALLPAPER_FILE), File(tmpDir, WALLPAPER_FILE))
                }
            }

            val backupDir = File(presetsDir, "${preset.id}.bak")
            if (backupDir.exists()) backupDir.deleteRecursively()
            val hadExisting = targetDir.exists()
            if (hadExisting && !targetDir.renameTo(backupDir)) {
                targetDir.copyRecursively(backupDir, overwrite = true)
                targetDir.deleteRecursively()
            }

            if (!tmpDir.renameTo(targetDir)) {
                try {
                    tmpDir.copyRecursively(targetDir, overwrite = true)
                    tmpDir.deleteRecursively()
                } catch (copyErr: Throwable) {
                    // Roll back to previous snapshot so data is never lost.
                    if (targetDir.exists()) targetDir.deleteRecursively()
                    if (backupDir.exists()) backupDir.renameTo(targetDir)
                    throw copyErr
                }
            }
            if (backupDir.exists()) backupDir.deleteRecursively()
        } catch (t: Throwable) {
            tmpDir.deleteRecursively()
            throw t
        }
    }

    /**
     * Restores [preset] and returns `true` if a full process restart is required (only for
     * legacy snapshots created before hot-switching), or `false` if the hot in-process switch
     * succeeded with zero process kill / black screen.
     * Returns `null` if restoration failed.
     */
    suspend fun restorePresetState(
        preset: ModePreset,
        deferActivityRecreate: Boolean = false,
    ): Boolean? = withContext(Dispatchers.IO) {
        val sourceDir = presetDir(preset.id)
        if (!hasSnapshot(preset.id)) {
            Log.w(TAG, "Cannot restore preset ${preset.id}: no snapshot exists")
            return@withContext null
        }

        val sharedPrefsJsonFile = File(sourceDir, SHARED_PREFS_JSON_FILE)
        val dataStoreJsonFile = File(sourceDir, DATASTORE_JSON_FILE)

        val canHotSwitch = sharedPrefsJsonFile.exists() && dataStoreJsonFile.exists()
        if (canHotSwitch) {
            val hotOk = restoreHotInProcess(
                preset = preset,
                sourceDir = sourceDir,
                sharedPrefsJsonFile = sharedPrefsJsonFile,
                dataStoreJsonFile = dataStoreJsonFile,
                deferActivityRecreate = deferActivityRecreate,
            )
            if (hotOk) {
                return@withContext false // No process restart needed!
            }
            Log.w(TAG, "Hot in-process switch failed for ${preset.id}, falling back to cold restore")
        }

        val coldOk = restoreColdFallback(preset, sourceDir)
        if (coldOk) true else null
    }

    private suspend fun restoreHotInProcess(
        preset: ModePreset,
        sourceDir: File,
        sharedPrefsJsonFile: File,
        dataStoreJsonFile: File,
        deferActivityRecreate: Boolean,
    ): Boolean {
        return try {
            // 1. Restore SharedPreferences in-memory via Editor (fires listeners immediately).
            restoreSharedPrefsJson(sharedPrefsJsonFile)

            // 2. Restore DataStore preferences in-memory via DataStore.edit (updates Compose/Flows live).
            restoreDataStoreJson(dataStoreJsonFile)

            // 3. Apply saved DeviceGridState and notify InvariantDeviceProfile with fresh cache.
            val gridStateFile = File(sourceDir, GRID_STATE_FILE)
            if (gridStateFile.exists()) {
                try {
                    val gridStateProto = LawnchairProto.GridState.parseFrom(gridStateFile.readBytes())
                    DeviceGridState(gridStateProto).writeToPrefs(context, true)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to restore DeviceGridState for preset ${preset.id}", t)
                }
            }

            withContext(Dispatchers.Main) {
                val idp = InvariantDeviceProfile.INSTANCE.get(context)
                PreferenceManager2.getInstance(context).withFreshCache {
                    idp.onPreferencesChanged(context)
                }
            }

            // 4. Restore Room AppDatabase tables (icon overrides, drawer folders, wallpapers) in-place.
            val prefsDbSrc = File(sourceDir, PREFS_DB_FILE)
            if (prefsDbSrc.exists()) {
                try {
                    val roomDb = AppDatabase.INSTANCE.get(context)
                    copyTablesIntoSupportDb(roomDb.openHelper.writableDatabase, prefsDbSrc)
                    roomDb.invalidationTracker.refreshVersionsAsync()
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to hot-restore AppDatabase tables", t)
                }
            }

            // 5. Restore LauncherModel's SQLite layout tables on MODEL_EXECUTOR and forceReload().
            val launcherDbSrc = File(sourceDir, LAUNCHER_DB_FILE)
            if (launcherDbSrc.exists()) {
                runOnModelExecutor {
                    val appState = LauncherAppState.INSTANCE.get(context)
                    val db = appState.model.modelDbController.db
                    copyTablesIntoSqliteDb(db, launcherDbSrc)
                    appState.iconCache.clearMemoryCache()
                    appState.model.forceReload()
                }
            }

            // 6. Restore optional wallpaper.
            if (preset.includeWallpaper) {
                restoreWallpaper(File(sourceDir, WALLPAPER_FILE))
            }

            // 7. Recreate Launcher activity in-process when no overlay is animating on its decorView.
            if (!deferActivityRecreate) {
                withContext(Dispatchers.Main) {
                    LawnchairLauncher.instance?.recreateIfNotScheduled()
                }
            }

            true
        } catch (t: Throwable) {
            Log.e(TAG, "Hot restore failed for preset ${preset.id}", t)
            false
        }
    }

    private fun restoreColdFallback(preset: ModePreset, sourceDir: File): Boolean {
        val dbDir = context.getDatabasePath(LawnchairBackup.LAUNCHER_DB_FILE_NAME).parentFile
        dbDir?.listFiles()?.forEach { file ->
            val name = file.name
            if (name.startsWith("launcher") || name.startsWith("restored") || name.startsWith(PREFS_DB_NAME)) {
                file.delete()
            }
        }

        val restoredDbFile = context.getDatabasePath(LawnchairBackup.RESTORED_DB_FILE_NAME)
        copyIfExists(File(sourceDir, LAUNCHER_DB_FILE), restoredDbFile)
        copyIfExists(File(sourceDir, PREFS_XML_FILE), sharedPrefsFile())
        copyIfExists(File(sourceDir, PREFS_DB_FILE), context.getDatabasePath(PREFS_DB_NAME))
        copyIfExists(File(sourceDir, DATASTORE_FILE), dataStoreFile())

        val gridStateFile = File(sourceDir, GRID_STATE_FILE)
        if (gridStateFile.exists()) {
            try {
                val gridStateProto = LawnchairProto.GridState.parseFrom(gridStateFile.readBytes())
                DeviceGridState(gridStateProto).writeToPrefs(context, true)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to restore DeviceGridState for preset ${preset.id}", t)
            }
        }

        val dbController = ModelDbController(context)
        RestoreDbTask.performRestore(context, dbController)

        if (preset.includeWallpaper) {
            restoreWallpaper(File(sourceDir, WALLPAPER_FILE))
        }

        return true
    }

    private fun snapshotSharedPrefsJson(dest: File) {
        val sp = context.getSharedPreferences(LauncherFiles.SHARED_PREFERENCES_KEY, Context.MODE_PRIVATE)
        val entries = mutableMapOf<String, TypedPrefEntry>()
        for ((key, value) in sp.all) {
            val entry = when (value) {
                is Boolean -> TypedPrefEntry("BOOL", value.toString())
                is Int -> TypedPrefEntry("INT", value.toString())
                is Long -> TypedPrefEntry("LONG", value.toString())
                is Float -> TypedPrefEntry("FLOAT", value.toString())
                is String -> TypedPrefEntry("STRING", value)
                is Set<*> -> TypedPrefEntry("STRING_SET", stringSet = value.filterIsInstance<String>())
                else -> null
            }
            if (entry != null) {
                entries[key] = entry
            }
        }
        dest.writeText(json.encodeToString(entries))
    }

    @SuppressLint("ApplySharedPref")
    private fun restoreSharedPrefsJson(src: File) {
        val entries = json.decodeFromString<Map<String, TypedPrefEntry>>(src.readText())
        val sp = context.getSharedPreferences(LauncherFiles.SHARED_PREFERENCES_KEY, Context.MODE_PRIVATE)
        val editor = sp.edit().clear()
        for ((key, entry) in entries) {
            when (entry.type) {
                "BOOL" -> editor.putBoolean(key, entry.value.toBoolean())
                "INT" -> entry.value.toIntOrNull()?.let { editor.putInt(key, it) }
                "LONG" -> entry.value.toLongOrNull()?.let { editor.putLong(key, it) }
                "FLOAT" -> entry.value.toFloatOrNull()?.let { editor.putFloat(key, it) }
                "STRING" -> editor.putString(key, entry.value)
                "STRING_SET" -> editor.putStringSet(key, entry.stringSet.toSet())
            }
        }
        editor.commit()
    }

    private suspend fun snapshotDataStoreJson(dest: File) {
        val ds = PreferenceManager2.getInstance(context).preferencesDataStore
        val prefsMap: Map<Preferences.Key<*>, Any> = ds.data.first().asMap()
        val entries = mutableMapOf<String, TypedPrefEntry>()
        for ((key, value) in prefsMap) {
            val entry = when (value) {
                is Boolean -> TypedPrefEntry("BOOL", value.toString())
                is Int -> TypedPrefEntry("INT", value.toString())
                is Long -> TypedPrefEntry("LONG", value.toString())
                is Float -> TypedPrefEntry("FLOAT", value.toString())
                is Double -> TypedPrefEntry("DOUBLE", value.toString())
                is String -> TypedPrefEntry("STRING", value)
                is Set<*> -> TypedPrefEntry("STRING_SET", stringSet = value.filterIsInstance<String>())
                is ByteArray -> TypedPrefEntry("BYTES", Base64.encodeToString(value, Base64.NO_WRAP))
                else -> null
            }
            if (entry != null) {
                entries[key.name] = entry
            }
        }
        dest.writeText(json.encodeToString(entries))
    }

    private suspend fun restoreDataStoreJson(src: File) {
        val entries = json.decodeFromString<Map<String, TypedPrefEntry>>(src.readText())
        val ds = PreferenceManager2.getInstance(context).preferencesDataStore
        ds.edit { mutable ->
            mutable.clear()
            for ((key, entry) in entries) {
                when (entry.type) {
                    "BOOL" -> mutable[booleanPreferencesKey(key)] = entry.value.toBoolean()
                    "INT" -> entry.value.toIntOrNull()?.let { mutable[intPreferencesKey(key)] = it }
                    "LONG" -> entry.value.toLongOrNull()?.let { mutable[longPreferencesKey(key)] = it }
                    "FLOAT" -> entry.value.toFloatOrNull()?.let { mutable[floatPreferencesKey(key)] = it }
                    "DOUBLE" -> entry.value.toDoubleOrNull()?.let { mutable[doublePreferencesKey(key)] = it }
                    "STRING" -> mutable[stringPreferencesKey(key)] = entry.value
                    "STRING_SET" -> mutable[stringSetPreferencesKey(key)] = entry.stringSet.toSet()
                    "BYTES" -> mutable[byteArrayPreferencesKey(key)] = Base64.decode(entry.value, Base64.NO_WRAP)
                }
            }
        }
    }

    private fun copyTablesIntoSqliteDb(targetDb: SQLiteDatabase, srcFile: File) {
        val tempSrc = File(context.cacheDir, "mode_preset_src_${System.nanoTime()}.db")
        try {
            copyIfExists(srcFile, tempSrc)
            targetDb.execSQL("ATTACH DATABASE ? AS preset_src", arrayOf(tempSrc.absolutePath))
            try {
                val targetTables = queryTableNames(targetDb, "main")
                val srcTables = queryTableNames(targetDb, "preset_src")
                val commonTables = targetTables.intersect(srcTables)

                targetDb.beginTransaction()
                try {
                    for (table in commonTables) {
                        val targetCols = queryColumnNames(targetDb, "main", table)
                        val srcCols = queryColumnNames(targetDb, "preset_src", table)
                        val commonCols = targetCols.intersect(srcCols)
                        if (commonCols.isEmpty()) continue
                        val colsSql = commonCols.joinToString(", ") { "\"$it\"" }
                        targetDb.execSQL("DELETE FROM main.\"$table\"")
                        targetDb.execSQL(
                            "INSERT INTO main.\"$table\" ($colsSql) SELECT $colsSql FROM preset_src.\"$table\"",
                        )
                    }
                    targetDb.setTransactionSuccessful()
                } finally {
                    targetDb.endTransaction()
                }
            } finally {
                try {
                    targetDb.execSQL("DETACH DATABASE preset_src")
                } catch (_: Throwable) {
                }
            }
        } finally {
            tempSrc.delete()
        }
    }

    private fun copyTablesIntoSupportDb(targetDb: SupportSQLiteDatabase, srcFile: File) {
        val tempSrc = File(context.cacheDir, "mode_preset_room_${System.nanoTime()}.db")
        try {
            copyIfExists(srcFile, tempSrc)
            targetDb.execSQL("PRAGMA foreign_keys = OFF")
            targetDb.execSQL("ATTACH DATABASE ? AS preset_src", arrayOf(tempSrc.absolutePath))
            try {
                val targetTables = querySupportTableNames(targetDb, "main")
                val srcTables = querySupportTableNames(targetDb, "preset_src")
                val commonTables = targetTables.intersect(srcTables)

                targetDb.beginTransaction()
                try {
                    for (table in commonTables) {
                        val targetCols = querySupportColumnNames(targetDb, "main", table)
                        val srcCols = querySupportColumnNames(targetDb, "preset_src", table)
                        val commonCols = targetCols.intersect(srcCols)
                        if (commonCols.isEmpty()) continue
                        val colsSql = commonCols.joinToString(", ") { "\"$it\"" }
                        targetDb.execSQL("DELETE FROM main.\"$table\"")
                        targetDb.execSQL(
                            "INSERT INTO main.\"$table\" ($colsSql) SELECT $colsSql FROM preset_src.\"$table\"",
                        )
                    }
                    targetDb.setTransactionSuccessful()
                } finally {
                    targetDb.endTransaction()
                }
            } finally {
                try {
                    targetDb.execSQL("DETACH DATABASE preset_src")
                } catch (_: Throwable) {
                }
                try {
                    targetDb.execSQL("PRAGMA foreign_keys = ON")
                } catch (_: Throwable) {
                }
            }
        } finally {
            tempSrc.delete()
        }
    }

    private fun queryTableNames(db: SQLiteDatabase, schema: String): Set<String> {
        val tables = mutableSetOf<String>()
        db.rawQuery(
            "SELECT name FROM $schema.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata' AND name != 'room_master_table'",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                tables.add(cursor.getString(0))
            }
        }
        return tables
    }

    private fun queryColumnNames(db: SQLiteDatabase, schema: String, table: String): Set<String> {
        val cols = mutableSetOf<String>()
        db.rawQuery("PRAGMA $schema.table_info(\"$table\")", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) cols.add(cursor.getString(nameIdx))
            }
        }
        return cols
    }

    private fun querySupportTableNames(db: SupportSQLiteDatabase, schema: String): Set<String> {
        val tables = mutableSetOf<String>()
        db.query(
            "SELECT name FROM $schema.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata' AND name != 'room_master_table'",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                tables.add(cursor.getString(0))
            }
        }
        return tables
    }

    private fun querySupportColumnNames(db: SupportSQLiteDatabase, schema: String, table: String): Set<String> {
        val cols = mutableSetOf<String>()
        db.query("PRAGMA $schema.table_info(\"$table\")").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) cols.add(cursor.getString(nameIdx))
            }
        }
        return cols
    }

    private fun runOnModelExecutor(block: () -> Unit) {
        val latch = CountDownLatch(1)
        var error: Throwable? = null
        Executors.MODEL_EXECUTOR.execute {
            try {
                block()
            } catch (t: Throwable) {
                error = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(10, TimeUnit.SECONDS)
        error?.let { throw it }
    }

    private fun restoreWallpaper(wallpaperFile: File) {
        if (!wallpaperFile.exists()) return
        try {
            val bitmap = BitmapFactory.decodeFile(wallpaperFile.absolutePath)
            if (bitmap != null) {
                WallpaperManager.getInstance(context).setBitmap(bitmap)
                bitmap.recycle()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to restore wallpaper", t)
        }
    }

    fun deletePresetFiles(presetId: String) {
        presetDir(presetId).deleteRecursively()
        File(presetsDir, "$presetId.tmp").deleteRecursively()
    }

    @SuppressLint("MissingPermission")
    private fun captureWallpaper(dest: File): Boolean {
        return try {
            val drawable = WallpaperManager.getInstance(context).drawable ?: return false
            val bitmap = drawable.toBitmap()
            dest.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not capture current wallpaper", t)
            false
        }
    }

    private fun copyIfExists(src: File, dst: File) {
        if (!src.exists()) return
        dst.parentFile?.mkdirs()
        src.inputStream().use { input ->
            dst.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun sharedPrefsFile(): File {
        val dir = context.cacheDir.parent
        return File(dir, "shared_prefs/${LauncherFiles.SHARED_PREFERENCES_KEY}.xml")
    }

    private fun dataStoreFile(): File {
        return File(context.filesDir, "datastore/$PREFS_DATASTORE_FILE_NAME")
    }

    private fun ensureDefaultPreset(config: ModePresetsConfig): ModePresetsConfig {
        if (config.presets.any { it.id == DEFAULT_PRESET_ID }) {
            return config
        }
        val defaultPreset = ModePreset(
            id = DEFAULT_PRESET_ID,
            name = "Default",
            includeWallpaper = false,
            isDefault = true,
        )
        return config.copy(presets = listOf(defaultPreset) + config.presets)
    }

    companion object {
        private const val TAG = "ModePresetStorage"
        private const val ROOT_DIR_NAME = "mode_presets"
        private const val CONFIG_FILE_NAME = "config.json"
        private const val PRESETS_DIR_NAME = "presets"

        private const val LAUNCHER_DB_FILE = "launcher.db"
        private const val PREFS_XML_FILE = "prefs.xml"
        private const val PREFS_DB_NAME = "preferences"
        private const val PREFS_DB_FILE = "preferences.db"
        private const val PREFS_DATASTORE_FILE_NAME = "preferences.preferences_pb"
        private const val DATASTORE_FILE = "preferences.preferences_pb"
        private const val SHARED_PREFS_JSON_FILE = "shared_prefs.json"
        private const val DATASTORE_JSON_FILE = "datastore_prefs.json"
        private const val GRID_STATE_FILE = "grid_state.pb"
        private const val WALLPAPER_FILE = "wallpaper.png"
    }
}
