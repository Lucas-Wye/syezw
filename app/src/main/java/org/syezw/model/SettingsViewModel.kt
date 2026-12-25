package org.syezw.model

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializer
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializer
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.syezw.data.AppDatabase
import org.syezw.data.Diary
import org.syezw.data.ProductOffer
import org.syezw.data.TodoTask
import org.syezw.preference.SettingsManager
import org.syezw.sync.DiaryImageRefItem
import org.syezw.sync.DiaryImageSyncItem
import org.syezw.sync.DiaryPayload
import org.syezw.sync.DiarySyncItem
import org.syezw.sync.ImageHashListResponse
import org.syezw.sync.ImageRefsResponse
import org.syezw.sync.ImageRefsUpsertRequest
import org.syezw.sync.ImageUploadBody
import org.syezw.sync.PeriodMeta
import org.syezw.sync.PeriodPayload
import org.syezw.sync.PeriodSyncItem
import org.syezw.sync.ProductPayload
import org.syezw.sync.ProductSyncItem
import org.syezw.sync.SyncCounts
import org.syezw.sync.SyncDownloadEnvelope
import org.syezw.sync.SyncDownloadRequest
import org.syezw.sync.SyncDownloadResponse
import org.syezw.sync.SyncMeta
import org.syezw.sync.SyncMetaResponse
import org.syezw.sync.SyncUploadRequest
import org.syezw.sync.SyncUploadResponse
import org.syezw.sync.TodoPayload
import org.syezw.sync.TodoSyncItem
import org.syezw.sync.Transfer
import org.syezw.sync.decryptFromBlob
import org.syezw.sync.deriveAesKeyFromPassphrase
import org.syezw.sync.encryptToBlob
import org.syezw.sync.imageBatches
import org.syezw.sync.imageHash
import org.syezw.sync.receiveImages
import org.syezw.sync.resumeOffset
import org.syezw.util.DIARY_IMAGES_FOLDER
import org.syezw.util.diaryImagesRelativePath
import org.syezw.util.normalizeDiaryImageName
import org.syezw.util.resolveDiaryImageFile
import org.syezw.util.resolveDiaryImagePath
import org.syezw.util.resolvePathFromDownloadsRelativePath
import org.syezw.worker.BackupWorker
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

data class UnusedDiaryImageState(
    val isChecking: Boolean = false,
    val hasChecked: Boolean = false,
    val unusedPaths: List<String> = emptyList(),
    val usedPaths: List<String> = emptyList(),
    val scannedPaths: List<String> = emptyList(),
    val lastCheckedAt: Long? = null,
)

data class SyncLogEntry(
    val timestamp: Long,
    val action: String,
    val success: Boolean,
    val message: String,
)

data class SyncCountSummary(
    val diaries: Int = 0,
    val todos: Int = 0,
    val periods: Int = 0,
    val imageUploads: Int = 0,
    val imageDownloads: Int = 0,
)

data class SyncProgressState(
    val inProgress: Boolean = false,
    val percent: Int = 0,
    val message: String = "",
)

class SettingsViewModel(
    private val application: Application,
    private val database: AppDatabase,
    private val dataStore: DataStore<Preferences>,
    private val settingsManager: SettingsManager,
) : AndroidViewModel(application) {
    private val gson =
        GsonBuilder().registerTypeAdapter(
            LocalDate::class.java,
            JsonDeserializer { json, _, _ ->
                LocalDate.parse(json.asString, DateTimeFormatter.ISO_LOCAL_DATE)
            },
        )
            // 注册 Serializer 是一个好习惯，尽管此 ViewModel 主要用于反序列化
            .registerTypeAdapter(
                LocalDate::class.java,
                JsonSerializer<LocalDate> { src, _, _ ->
                    JsonPrimitive(src.format(DateTimeFormatter.ISO_LOCAL_DATE))
                },
            ).create()

    private object PreferencesKeys {
        val PERIOD_TRACKING_ENABLED = booleanPreferencesKey("period_tracking_enabled")
        val PERIOD_DATA = stringPreferencesKey("period_data_json")
        val TRADE_RECORD_STATE = stringPreferencesKey("trade_record_state_json")
        val REMOTE_API_BASE_URL = stringPreferencesKey("remote_api_base_url")
        val REMOTE_API_KEY = stringPreferencesKey("remote_api_key")
        val AES_PASSPHRASE = stringPreferencesKey("aes_passphrase")
        val LAST_UPLOAD_AT = stringPreferencesKey("last_upload_at")
        val LAST_DOWNLOAD_AT = stringPreferencesKey("last_download_at")
        val LAST_UPLOAD_FAILED = booleanPreferencesKey("last_upload_failed")
        val LAST_DOWNLOAD_FAILED = booleanPreferencesKey("last_download_failed")
        val SYNC_LOGS = stringPreferencesKey("sync_logs_json")
    }

    private val minUploadIntervalMs = 30_000L
    private val maxSyncLogs = 200
    private val maxSyncLogAgeMs = 7L * 24 * 60 * 60 * 1000
    private val maxUploadBatchBytes = 512 * 1024

    private val _uploadProgress = MutableStateFlow(SyncProgressState())
    val uploadProgress = _uploadProgress.asStateFlow()

    private val _downloadProgress = MutableStateFlow(SyncProgressState())
    val downloadProgress = _downloadProgress.asStateFlow()

    private val _lastUploadSummary = MutableStateFlow<String?>(null)
    val lastUploadSummary = _lastUploadSummary.asStateFlow()

    private val _lastDownloadSummary = MutableStateFlow<String?>(null)
    val lastDownloadSummary = _lastDownloadSummary.asStateFlow()

    val defaultAuthor: Flow<String> = settingsManager.defaultAuthorFlow

    val dateTogether: Flow<String> = settingsManager.dateFlow

    val tradeRecordState: Flow<TradeRecordState> =
        dataStore.data.map { preferences ->
            TradeJson.tradeRecordStateFromJson(preferences[PreferencesKeys.TRADE_RECORD_STATE])
        }

    val isPeriodTrackingEnabledStateFlow: Flow<Boolean> =
        dataStore.data.map { preferences ->
            preferences[PreferencesKeys.PERIOD_TRACKING_ENABLED] ?: false
        }

    val isPeriodTrackingEnabled =
        isPeriodTrackingEnabledStateFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = false,
        )
    val periodData: Flow<String> =
        dataStore.data.map { preferences ->
            preferences[PreferencesKeys.PERIOD_DATA] ?: ""
        }

    private val _unusedDiaryImageState = MutableStateFlow(UnusedDiaryImageState())
    val unusedDiaryImageState = _unusedDiaryImageState.asStateFlow()

    fun updateDefaultAuthor(newAuthor: String) {
        viewModelScope.launch {
            settingsManager.setDefaultAuthor(newAuthor)
        }
    }

    fun updateDate(newDate: String) {
        viewModelScope.launch {
            settingsManager.setDate(newDate)
        }
    }

    fun setPeriodTrackingEnabled(isEnabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[PreferencesKeys.PERIOD_TRACKING_ENABLED] = isEnabled
            }
        }
    }

    fun updateTradeRecordState(newState: TradeRecordState) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[PreferencesKeys.TRADE_RECORD_STATE] =
                    TradeJson.tradeRecordStateToJson(newState)
            }
        }
    }

    val loveBgImageUri: Flow<String?> = settingsManager.loveBgImageUriFlow

    val loveBgEnabled: Flow<Boolean> = settingsManager.loveBgEnabledFlow

    val gpsEnabled: Flow<Boolean> =
        dataStore.data.map { preferences ->
            preferences[GpsPrefKeys.GPS_ENABLED] ?: false
        }

    val gpsPriority: Flow<String> =
        dataStore.data.map { preferences ->
            preferences[GpsPrefKeys.GPS_PRIORITY] ?: "balanced"
        }

    val gpsIntervalMs: Flow<Long> =
        dataStore.data.map { preferences ->
            preferences[GpsPrefKeys.GPS_INTERVAL_MS]?.toLongOrNull() ?: 10_000L
        }

    val gpsFastestIntervalMs: Flow<Long> =
        dataStore.data.map { preferences ->
            preferences[GpsPrefKeys.GPS_FASTEST_INTERVAL_MS]?.toLongOrNull() ?: 5_000L
        }

    val gpsWorkmanagerStartTime: Flow<Long> =
        dataStore.data.map { preferences ->
            preferences[GpsPrefKeys.GPS_WORKMANAGER_START_TIME]?.toLongOrNull() ?: 0L
        }

    val remoteApiBaseUrl: Flow<String> =
        dataStore.data.map { preferences ->
            preferences[PreferencesKeys.REMOTE_API_BASE_URL] ?: ""
        }

    val remoteApiKey: Flow<String> =
        dataStore.data.map { preferences ->
            preferences[PreferencesKeys.REMOTE_API_KEY] ?: ""
        }

    val aesPassphrase: Flow<String> =
        dataStore.data.map { preferences ->
            preferences[PreferencesKeys.AES_PASSPHRASE] ?: ""
        }

    val syncLogs: Flow<List<SyncLogEntry>> =
        dataStore.data.map { preferences ->
            val json = preferences[PreferencesKeys.SYNC_LOGS] ?: "[]"
            runCatching {
                val type = object : TypeToken<List<SyncLogEntry>>() {}.type
                gson.fromJson<List<SyncLogEntry>>(json, type)
            }.getOrDefault(emptyList())
        }

    suspend fun setLoveBgImageUri(uri: String?) {
        settingsManager.setLoveBgImageUri(uri)
    }

    suspend fun setLoveBgEnabled(enabled: Boolean) {
        settingsManager.setLoveBgEnabled(enabled)
    }

    fun setGpsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[GpsPrefKeys.GPS_ENABLED] = enabled
            }
        }
    }

    fun setGpsPriority(priority: String) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[GpsPrefKeys.GPS_PRIORITY] = priority
            }
        }
    }

    fun setGpsIntervalMs(intervalMs: Long) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[GpsPrefKeys.GPS_INTERVAL_MS] = intervalMs.toString()
            }
        }
    }

    fun setGpsFastestIntervalMs(intervalMs: Long) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[GpsPrefKeys.GPS_FASTEST_INTERVAL_MS] = intervalMs.toString()
            }
        }
    }

    fun exportGpsData() {
        viewModelScope.launch(Dispatchers.IO) {
            suspend fun showToast(
                message: String,
                long: Boolean = true,
            ) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        application,
                        message,
                        if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                    ).show()
                }
            }

            val locations =
                try {
                    database.gpsLocationDao().getAllList()
                } catch (e: SQLiteException) {
                    showToast("导出失败: ${e.message}")
                    return@launch
                } catch (e: IllegalStateException) {
                    showToast("导出失败: ${e.message}")
                    return@launch
                }
            if (locations.isEmpty()) {
                showToast("暂无GPS数据可导出", long = false)
                return@launch
            }
            val sdf = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault())
            val fileName = "syezw_gps_${sdf.format(java.util.Date())}.csv"
            val lineSdf =
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            val sb = StringBuilder()
            sb.appendLine("latitude,longitude,accuracy,altitude,speed,timestamp,endtime,author")
            for (loc in locations) {
                val ts = lineSdf.format(java.util.Date(loc.timestamp))
                val endTs = loc.endTimestamp?.let { lineSdf.format(java.util.Date(it)) } ?: ""
                sb.appendLine(
                    "${loc.latitude},${loc.longitude},${loc.accuracy ?: ""},${loc.altitude ?: ""},${loc.speed ?: ""},$ts,$endTs,${loc.author}",
                )
            }
            val values =
                ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
            val uri =
                try {
                    application.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values,
                    )
                } catch (e: SecurityException) {
                    showToast("导出失败: ${e.message}")
                    return@launch
                }
            if (uri == null) {
                showToast("导出失败：无法创建文件")
                return@launch
            }
            try {
                application.contentResolver.openOutputStream(uri)?.use { output ->
                    output.write(sb.toString().toByteArray(Charsets.UTF_8))
                } ?: run {
                    showToast("导出失败：无法写入文件")
                    return@launch
                }
            } catch (e: IOException) {
                showToast("导出失败: ${e.message}")
                return@launch
            } catch (e: SecurityException) {
                showToast("导出失败: ${e.message}")
                return@launch
            }
            showToast("GPS数据已导出到下载目录")
        }
    }

    fun updateRemoteApiBaseUrl(url: String) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[PreferencesKeys.REMOTE_API_BASE_URL] = url
            }
        }
    }

    fun updateRemoteApiKey(key: String) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[PreferencesKeys.REMOTE_API_KEY] = key
            }
        }
    }

    fun updateAesPassphrase(passphrase: String) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[PreferencesKeys.AES_PASSPHRASE] = passphrase
            }
        }
    }

    fun updatePeriodData(jsonData: String) {
        viewModelScope.launch {
            dataStore.edit { settings ->
                settings[PreferencesKeys.PERIOD_DATA] = jsonData
            }
        }
    }

    fun exportData() {
        val workRequest = OneTimeWorkRequestBuilder<BackupWorker>().build()
        WorkManager.getInstance(application).enqueue(workRequest)
        Toast.makeText(application, "正在后台导出数据...", Toast.LENGTH_SHORT).show()
    }

    fun checkUnusedDiaryImages() {
        viewModelScope.launch(Dispatchers.IO) {
            _unusedDiaryImageState.value =
                _unusedDiaryImageState.value.copy(
                    isChecking = true,
                    lastCheckedAt = System.currentTimeMillis(),
                )
            try {
                val usedPaths =
                    database.diaryDao().getAllEntriesList()
                        .flatMap { it.imageUris }
                        .mapNotNull {
                            try {
                                File(resolveDiaryImagePath(it)).canonicalPath
                            } catch (e: Exception) {
                                null
                            }
                        }
                        .toSet()

                val downloadsDir =
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val scanned = loadDiaryImagesFromMediaStore(downloadsDir)
                val unused = scanned.filter { it !in usedPaths }

                _unusedDiaryImageState.value =
                    UnusedDiaryImageState(
                        isChecking = false,
                        hasChecked = true,
                        unusedPaths = unused.sorted(),
                        usedPaths = usedPaths.sorted(),
                        scannedPaths = scanned.sorted(),
                        lastCheckedAt = System.currentTimeMillis(),
                    )
            } catch (e: Exception) {
                e.printStackTrace()
                _unusedDiaryImageState.value =
                    UnusedDiaryImageState(
                        isChecking = false,
                        hasChecked = true,
                        unusedPaths = emptyList(),
                        usedPaths = emptyList(),
                        scannedPaths = emptyList(),
                        lastCheckedAt = System.currentTimeMillis(),
                    )
            }
        }
    }

    private fun loadDiaryImagesFromMediaStore(downloadsDir: File): List<String> {
        val result = mutableListOf<String>()
        val relativePath = diaryImagesRelativePath()
        val resolver = application.contentResolver
        val projection =
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.MIME_TYPE,
            )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val selectionArgs = arrayOf(relativePath)
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null,
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx) ?: continue
                val rel = cursor.getString(relIdx) ?: relativePath
                val mime = cursor.getString(mimeIdx) ?: ""
                if (!mime.startsWith("image/")) continue
                val path = resolvePathFromDownloadsRelativePath(downloadsDir, rel, name)
                try {
                    result.add(path.canonicalPath)
                } catch (e: Exception) {
                    result.add(path.absolutePath)
                }
            }
        }
        if (result.isEmpty()) {
            val diaryImageDir = File(downloadsDir, DIARY_IMAGES_FOLDER)
            if (diaryImageDir.exists() && diaryImageDir.isDirectory) {
                diaryImageDir.listFiles()
                    ?.filter { it.isFile }
                    ?.mapNotNull {
                        try {
                            it.canonicalPath
                        } catch (e: Exception) {
                            null
                        }
                    }
                    ?.let { result.addAll(it) }
            }
        }
        return result
    }

    fun importData(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = application.applicationContext
            try {
                val tree = DocumentFile.fromTreeUri(context, uri)
                if (tree == null || !tree.exists()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "无法访问选定的文件夹", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val files = tree.listFiles()

                // Helper to find latest file
                fun findLatest(prefix: String): DocumentFile? {
                    return files.filter { it.name?.startsWith(prefix) == true && it.name?.endsWith(".json") == true }
                        .maxByOrNull { it.name ?: "" }
                }

                val diaryFile = findLatest("diary_backup")
                val todoFile = findLatest("todo_backup")
                val periodFile = findLatest("period_backup")

                var importedCount = 0

                // Import Diary
                if (diaryFile != null) {
                    val json = readJson(context, diaryFile.uri)
                    if (json.isNotEmpty()) {
                        val type = object : TypeToken<List<Diary>>() {}.type
                        val diaries: List<Diary> = gson.fromJson(json, type)
                        val existing = database.diaryDao().getAllEntriesList()
                        for (item in diaries) {
                            if (existing.none { it.content == item.content && it.timestamp == item.timestamp }) {
                                database.diaryDao().insert(item.copy(id = 0))
                                importedCount++
                            }
                        }
                    }
                }

                // Import Todo
                if (todoFile != null) {
                    val json = readJson(context, todoFile.uri)
                    if (json.isNotEmpty()) {
                        val type = object : TypeToken<List<TodoTask>>() {}.type
                        val todos: List<TodoTask> = gson.fromJson(json, type)
                        val existing = database.todoTaskDao().getAllTasksList()
                        for (item in todos) {
                            if (existing.none { it.name == item.name && it.createdAt == item.createdAt }) {
                                database.todoTaskDao().insert(item.copy(id = 0))
                                importedCount++
                            }
                        }
                    }
                }

                // Import Period
                if (periodFile != null) {
                    val json = readJson(context, periodFile.uri)
                    if (json.isNotEmpty()) {
                        val type = object : TypeToken<List<PeriodRecord>>() {}.type
                        val periods: List<PeriodRecord> = gson.fromJson(json, type)
                        database.periodDao().upsertAll(periods)
                        importedCount += periods.size
                    }
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        "导入完成，共处理 $importedCount 条记录",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "导入失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun readJson(
        context: Context,
        uri: Uri,
    ): String {
        return context.contentResolver.openInputStream(uri)?.use { inputStream ->
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                reader.readText()
            }
        } ?: ""
    }

    fun syncUpload() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (_uploadProgress.value.inProgress) {
                    return@launch
                }
                setUploadProgress(true, 0, "准备上传")
                val prefs = dataStore.data.first()
                val lastUploadAt = prefs[PreferencesKeys.LAST_UPLOAD_AT]?.toLongOrNull() ?: 0L
                val lastUploadFailed = prefs[PreferencesKeys.LAST_UPLOAD_FAILED] ?: false
                val now = System.currentTimeMillis()
                val elapsed = now - lastUploadAt
                if (!lastUploadFailed && elapsed in 0 until minUploadIntervalMs) {
                    val waitSeconds = ((minUploadIntervalMs - elapsed) / 1000L) + 1
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            application,
                            "上传过于频繁，请 $waitSeconds 秒后再试",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    setUploadProgress(false, 0, "")
                    return@launch
                }

                val apiBaseUrl = remoteApiBaseUrl.first().trim()
                val apiKey = remoteApiKey.first().trim()
                val passphrase = aesPassphrase.first()
                if (apiBaseUrl.isBlank() || passphrase.isBlank() || apiKey.isBlank()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            application,
                            "请先配置远程地址、API Key和AES密钥",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    appendSyncLog("upload", false, "缺少远程地址或API Key或AES密钥")
                    setUploadProgress(false, 0, "")
                    return@launch
                }
                appendSyncLog("upload", true, "开始上传")
                val key = deriveAesKeyFromPassphrase(passphrase)
                setUploadProgress(true, 10, "检查差异")

                // 获取服务器元数据，对比后只上传服务端缺失或更新的数据
                val serverMeta = fetchRemoteMeta(apiBaseUrl, apiKey)
                val serverDiaryMeta = serverMeta?.diaries?.associateBy { it.uuid } ?: emptyMap()
                val serverTodoMeta = serverMeta?.todos?.associateBy { it.uuid } ?: emptyMap()
                val serverPeriodMeta =
                    serverMeta?.periods?.associateBy { it.startDate } ?: emptyMap()
                val serverProductMeta = serverMeta?.products?.associateBy { it.uuid } ?: emptyMap()

                val diaryIds = mutableListOf<Int>()
                val diaries =
                    database.diaryDao().getAllEntriesList()
                        .filter { diary ->
                            val server = serverDiaryMeta[diary.uuid]
                            server == null || diary.updatedAt > server.updatedAt
                        }
                        .also { diaryIds.addAll(it.map { d -> d.id }) }
                        .map { diary ->
                            val payload =
                                DiaryPayload(
                                    content = diary.content,
                                    tags = diary.tags,
                                    location = diary.location,
                                    imageUris = diary.imageUris.map(::normalizeDiaryImageName),
                                )
                            val payloadJson = gson.toJson(payload)
                            DiarySyncItem(
                                uuid = diary.uuid,
                                author = diary.author,
                                timestamp = diary.timestamp,
                                updatedAt = diary.updatedAt,
                                payload = encryptToBlob(payloadJson.toByteArray(Charsets.UTF_8), key),
                            )
                        }

                val todoIds = mutableListOf<Int>()
                val todos =
                    database.todoTaskDao().getAllTasksList()
                        .filter { task ->
                            val server = serverTodoMeta[task.uuid]
                            server == null || task.updatedAt > server.updatedAt
                        }
                        .also { todoIds.addAll(it.map { t -> t.id }) }
                        .map { task ->
                            val payload = TodoPayload(name = task.name)
                            val payloadJson = gson.toJson(payload)
                            TodoSyncItem(
                                uuid = task.uuid,
                                author = task.author,
                                isCompleted = task.isCompleted,
                                createdAt = task.createdAt,
                                completedAt = task.completedAt,
                                updatedAt = task.updatedAt,
                                payload = encryptToBlob(payloadJson.toByteArray(Charsets.UTF_8), key),
                            )
                        }

                val periodStartDates = mutableListOf<Long>()
                val periods =
                    database.periodDao().getAllRecords().first()
                        .filter { record ->
                            val server = serverPeriodMeta[record.startDate.toString()]
                            server == null || record.updatedAt > server.updatedAt
                        }
                        .also { periodStartDates.addAll(it.map { p -> p.startDate.toEpochDay() }) }
                        .map { record ->
                            val payload = PeriodPayload(notes = record.notes)
                            val payloadJson = gson.toJson(payload)
                            PeriodSyncItem(
                                startDate = record.startDate.toString(),
                                endDate = record.endDate.toString(),
                                updatedAt = record.updatedAt,
                                payload = encryptToBlob(payloadJson.toByteArray(Charsets.UTF_8), key),
                            )
                        }

                val images = emptyList<DiaryImageSyncItem>()
                val products =
                    database.productOfferDao().getAllList()
                        .filter { offer -> serverProductMeta[offer.uuid]?.updatedAt?.let { offer.updatedAt > it } ?: true }
                        .map { offer ->
                            ProductSyncItem(
                                id = offer.uuid,
                                name = offer.name,
                                timestamp = offer.timestamp,
                                updatedAt = offer.updatedAt,
                                discount = offer.discount,
                                notes = offer.notes,
                                payload =
                                    encryptToBlob(
                                        gson.toJson(
                                            ProductPayload(
                                                merchant = offer.merchant,
                                                price = offer.price,
                                                discount = offer.discount,
                                                quantity = offer.quantity,
                                                quantityUnit = offer.quantityUnit,
                                                notes = offer.notes,
                                            ),
                                        ).toByteArray(),
                                        key,
                                    ),
                            )
                        }

                val totalTextItems = diaries.size + todos.size + periods.size
                var processedTextItems = 0

                fun updateTextProgress() {
                    val percent =
                        if (totalTextItems == 0) 80 else (processedTextItems * 80 / totalTextItems)
                    setUploadProgress(
                        true,
                        percent,
                        "上传文本 $processedTextItems/$totalTextItems",
                    )
                }

                updateTextProgress()

                val diaryBatches = chunkBySize(diaries, maxUploadBatchBytes)
                for (batch in diaryBatches) {
                    val resp =
                        sendUploadBatch(apiBaseUrl, apiKey, batch, emptyList(), emptyList(), images)
                    if (resp == null || !resp.ok) {
                        val msg = resp?.message ?: "上传失败"
                        withContext(Dispatchers.Main) {
                            Toast.makeText(application, msg, Toast.LENGTH_LONG).show()
                        }
                        appendSyncLog("upload", false, msg)
                        setUploadProgress(false, 0, "")
                        return@launch
                    }
                    processedTextItems += batch.size
                    updateTextProgress()
                }

                val todoBatches = chunkBySize(todos, maxUploadBatchBytes)
                for (batch in todoBatches) {
                    val resp =
                        sendUploadBatch(apiBaseUrl, apiKey, emptyList(), batch, emptyList(), images)
                    if (resp == null || !resp.ok) {
                        val msg = resp?.message ?: "上传失败"
                        withContext(Dispatchers.Main) {
                            Toast.makeText(application, msg, Toast.LENGTH_LONG).show()
                        }
                        appendSyncLog("upload", false, msg)
                        setUploadProgress(false, 0, "")
                        return@launch
                    }
                    processedTextItems += batch.size
                    updateTextProgress()
                }

                val periodBatches = chunkBySize(periods, maxUploadBatchBytes)
                for (batch in periodBatches) {
                    val resp =
                        sendUploadBatch(apiBaseUrl, apiKey, emptyList(), emptyList(), batch, images)
                    if (resp == null || !resp.ok) {
                        val msg = resp?.message ?: "上传失败"
                        withContext(Dispatchers.Main) {
                            Toast.makeText(application, msg, Toast.LENGTH_LONG).show()
                        }
                        appendSyncLog("upload", false, msg)
                        setUploadProgress(false, 0, "")
                        return@launch
                    }
                    processedTextItems += batch.size
                    updateTextProgress()
                }

                val productBatches = chunkBySize(products, maxUploadBatchBytes)
                for (batch in productBatches) {
                    val resp = sendUploadBatch(apiBaseUrl, apiKey, emptyList(), emptyList(), emptyList(), emptyList(), batch)
                    if (resp == null || !resp.ok) {
                        val msg = resp?.message ?: "上传商品失败"
                        appendSyncLog("upload", false, msg)
                        setUploadProgress(false, 0, "")
                        return@launch
                    }
                }

                val imageUploadCount =
                    syncImageUploads(key, apiKey) { done, total ->
                        val percent = if (total == 0) 100 else 80 + (done * 20 / total)
                        setUploadProgress(true, percent, "上传图片 $done/$total")
                    }

                val summary =
                    SyncCountSummary(
                        diaries = diaries.size,
                        todos = todos.size,
                        periods = periods.size,
                        imageUploads = imageUploadCount,
                    )
                _lastUploadSummary.value =
                    "上传完成：diary ${summary.diaries}，todo ${summary.todos}，period ${summary.periods}，product ${products.size}，image ${summary.imageUploads}"
                appendSyncLog(
                    "upload",
                    true,
                    _lastUploadSummary.value ?: "上传完成",
                )
                dataStore.edit { settings ->
                    settings[PreferencesKeys.LAST_UPLOAD_AT] = now.toString()
                    settings[PreferencesKeys.LAST_UPLOAD_FAILED] = false
                }
                setUploadProgress(false, 100, "")
            } catch (e: Exception) {
                e.printStackTrace()
                val isTimeout = e is java.net.SocketTimeoutException
                val message =
                    if (isTimeout) {
                        "上传超时，服务器可能已收到"
                    } else {
                        "上传失败: ${e.message}"
                    }
                withContext(Dispatchers.Main) {
                    Toast.makeText(application, message, Toast.LENGTH_LONG).show()
                }
                appendSyncLog("upload", false, message)
                dataStore.edit { settings ->
                    settings[PreferencesKeys.LAST_UPLOAD_FAILED] = true
                }
                setUploadProgress(false, 0, "")
            }
        }
    }

    fun syncDownload() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (_downloadProgress.value.inProgress) {
                    return@launch
                }
                val prefs = dataStore.data.first()
                val lastDownloadAt =
                    prefs[PreferencesKeys.LAST_DOWNLOAD_AT]?.toLongOrNull() ?: 0L
                val lastDownloadFailed = prefs[PreferencesKeys.LAST_DOWNLOAD_FAILED] ?: false
                val now = System.currentTimeMillis()
                val elapsed = now - lastDownloadAt
                if (!lastDownloadFailed && elapsed in 0 until minUploadIntervalMs) {
                    val waitSeconds = ((minUploadIntervalMs - elapsed) / 1000L) + 1
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            application,
                            "下载过于频繁，请 $waitSeconds 秒后再试",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    setDownloadProgress(false, 0, "")
                    return@launch
                }

                setDownloadProgress(true, 0, "准备下载")
                val apiBaseUrl = remoteApiBaseUrl.first().trim()
                val apiKey = remoteApiKey.first().trim()
                val passphrase = aesPassphrase.first()
                if (apiBaseUrl.isBlank() || passphrase.isBlank() || apiKey.isBlank()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            application,
                            "请先配置远程地址、API Key和AES密钥",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    appendSyncLog("download", false, "缺少远程地址或API Key或AES密钥")
                    setDownloadProgress(false, 0, "")
                    return@launch
                }
                appendSyncLog("download", true, "开始下载")
                val key = deriveAesKeyFromPassphrase(passphrase)
                setDownloadProgress(true, 10, "检查差异")
                val localDiaryMeta =
                    database.diaryDao().getAllEntriesList()
                        .map { SyncMeta(uuid = it.uuid, updatedAt = it.updatedAt) }
                val localTodoMeta =
                    database.todoTaskDao().getAllTasksList()
                        .map { SyncMeta(uuid = it.uuid, updatedAt = it.updatedAt) }
                val localPeriodMeta =
                    database.periodDao().getAllRecords().first()
                        .map {
                            PeriodMeta(
                                startDate = it.startDate.toString(),
                                updatedAt = it.updatedAt,
                            )
                        }
                val localProductMeta = database.productOfferDao().getAllList().map { SyncMeta(it.uuid, it.updatedAt) }
                val requestBody =
                    SyncDownloadRequest(
                        diaries = localDiaryMeta,
                        todos = localTodoMeta,
                        periods = localPeriodMeta,
                        products = localProductMeta,
                    )
                val json = gson.toJson(requestBody)
                val request =
                    Request.Builder()
                        .url("${apiBaseUrl.trimEnd('/')}/sync/download")
                        .addHeader("X-API-Key", apiKey)
                        .post(json.toRequestBody("application/json".toMediaType()))
                        .build()

                val responseBody =
                    httpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    application,
                                    "下载失败: ${response.code}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            appendSyncLog("download", false, "下载失败: ${response.code}")
                            setDownloadProgress(false, 0, "")
                            return@launch
                        }
                        response.body?.string() ?: ""
                    }

                val envelope = gson.fromJson(responseBody, SyncDownloadEnvelope::class.java)
                if (!envelope.ok) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            application,
                            "下载失败: ${envelope.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    appendSyncLog("download", false, "下载失败: ${envelope.message}")
                    dataStore.edit { settings ->
                        settings[PreferencesKeys.LAST_DOWNLOAD_FAILED] = true
                    }
                    setDownloadProgress(false, 0, "")
                    return@launch
                }
                val response = envelope.data
                setDownloadProgress(true, 80, "处理数据")
                val decryptOk = applyDownloadedData(response, key)
                val imageDownloadCount =
                    syncImageDownloads(key, apiKey) { done, total ->
                        val percent = if (total == 0) 100 else 80 + (done * 20 / total)
                        setDownloadProgress(true, percent, "下载图片 $done/$total")
                    }
                val summary =
                    SyncCountSummary(
                        diaries = response.diaries.size,
                        todos = response.todos.size,
                        periods = response.periods.size,
                        imageDownloads = imageDownloadCount,
                    )
                _lastDownloadSummary.value =
                    "下载完成：diary ${summary.diaries}，todo ${summary.todos}，period ${summary.periods}，image ${summary.imageDownloads}"
                appendSyncLog(
                    "download",
                    true,
                    _lastDownloadSummary.value ?: "下载完成",
                )
                if (!decryptOk) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            application,
                            "下载完成，但有部分数据解密失败，请检查AES密钥是否一致",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                dataStore.edit { settings ->
                    settings[PreferencesKeys.LAST_DOWNLOAD_AT] = now.toString()
                    settings[PreferencesKeys.LAST_DOWNLOAD_FAILED] = false
                }
                setDownloadProgress(false, 100, "")
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Toast.makeText(application, "下载失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
                appendSyncLog("download", false, "下载异常: ${e.message}")
                dataStore.edit { settings ->
                    settings[PreferencesKeys.LAST_DOWNLOAD_FAILED] = true
                }
                setDownloadProgress(false, 0, "")
            }
        }
    }

    private suspend fun applyDownloadedData(
        response: SyncDownloadResponse,
        key: javax.crypto.spec.SecretKeySpec,
    ): Boolean {
        var failedDiaries = 0
        var failedTodos = 0
        var failedPeriods = 0

        val localDiaries = database.diaryDao().getAllEntriesList().associateBy { it.uuid }
        for (item in response.diaries) {
            try {
                val payloadJson = String(decryptFromBlob(item.payload, key), Charsets.UTF_8)
                val payload = gson.fromJson(payloadJson, DiaryPayload::class.java)
                val existing = localDiaries[item.uuid]
                val updatedDiary =
                    Diary(
                        id = existing?.id ?: 0,
                        uuid = item.uuid,
                        content = payload.content,
                        author = item.author,
                        tags = payload.tags,
                        timestamp = item.timestamp,
                        updatedAt = item.updatedAt,
                        location = payload.location,
                        imageUris = payload.imageUris,
                    )
                if (existing == null) {
                    database.diaryDao().insert(updatedDiary)
                } else if (item.updatedAt > existing.updatedAt) {
                    database.diaryDao().update(updatedDiary)
                }
            } catch (e: Exception) {
                failedDiaries += 1
                appendSyncLog("download", false, "解密日记失败: ${item.uuid} (${e.message})")
            }
        }

        val localTodos = database.todoTaskDao().getAllTasksList().associateBy { it.uuid }
        for (item in response.todos) {
            try {
                val payloadJson = String(decryptFromBlob(item.payload, key), Charsets.UTF_8)
                val payload = gson.fromJson(payloadJson, TodoPayload::class.java)
                val existing = localTodos[item.uuid]
                val updated =
                    TodoTask(
                        id = existing?.id ?: 0,
                        uuid = item.uuid,
                        name = payload.name,
                        author = item.author,
                        isCompleted = item.isCompleted,
                        createdAt = item.createdAt,
                        completedAt = item.completedAt,
                        updatedAt = item.updatedAt,
                    )
                if (existing == null) {
                    database.todoTaskDao().insert(updated)
                } else if (item.updatedAt > existing.updatedAt) {
                    database.todoTaskDao().update(updated)
                }
            } catch (e: Exception) {
                failedTodos += 1
                appendSyncLog("download", false, "解密待办失败: ${item.uuid} (${e.message})")
            }
        }

        val localPeriods = database.periodDao().getAllRecords().first().associateBy { it.startDate }
        for (item in response.periods) {
            try {
                val payloadJson = String(decryptFromBlob(item.payload, key), Charsets.UTF_8)
                val payload = gson.fromJson(payloadJson, PeriodPayload::class.java)
                val startDate = LocalDate.parse(item.startDate)
                val endDate = LocalDate.parse(item.endDate)
                val existing = localPeriods[startDate]
                val updated =
                    PeriodRecord(
                        startDate = startDate,
                        endDate = endDate,
                        notes = payload.notes,
                        updatedAt = item.updatedAt,
                    )
                if (existing == null) {
                    database.periodDao().upsert(updated)
                } else if (item.updatedAt > existing.updatedAt) {
                    database.periodDao().upsert(updated)
                }
            } catch (e: Exception) {
                failedPeriods += 1
                appendSyncLog("download", false, "解密周期失败: ${item.startDate} (${e.message})")
            }
        }

        val localProducts = database.productOfferDao().getAllList().associateBy { it.uuid }
        for (item in response.products) {
            try {
                val payload = gson.fromJson(String(decryptFromBlob(item.payload, key), Charsets.UTF_8), ProductPayload::class.java)
                val existing = localProducts[item.id]
                val updated =
                    ProductOffer(
                        id = existing?.id ?: 0,
                        uuid = item.id,
                        name = item.name,
                        merchant = payload.merchant,
                        price = payload.price,
                        discount = payload.discount.takeIf { it > 0 } ?: item.discount.takeIf { it > 0 } ?: 1.0,
                        quantity = payload.quantity,
                        quantityUnit = payload.quantityUnit,
                        notes = payload.notes.orEmpty().ifBlank { item.notes.orEmpty() },
                        timestamp = item.timestamp,
                        updatedAt = item.updatedAt,
                    )
                if (existing == null) {
                    database.productOfferDao().insert(updated)
                } else if (item.updatedAt > existing.updatedAt) {
                    database.productOfferDao().update(updated)
                }
            } catch (e: Exception) {
                appendSyncLog("download", false, "解密商品失败: ${item.id} (${e.message})")
            }
        }

        if (failedDiaries + failedTodos + failedPeriods > 0) {
            appendSyncLog(
                "download",
                false,
                "部分解密失败: diary $failedDiaries, todo $failedTodos, period $failedPeriods",
            )
        }

        // Images are fetched on demand.
        return failedDiaries + failedTodos + failedPeriods == 0
    }

    private val imageDownloadMutex = Mutex()

    suspend fun fetchImageFromRemote(
        diaryUuid: String,
        fileName: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val passphrase = aesPassphrase.first()
                val apiKey = remoteApiKey.first().trim()
                if (passphrase.isBlank() || apiKey.isBlank()) return@withContext false
                syncImageDownloads(deriveAesKeyFromPassphrase(passphrase), apiKey, diaryUuid, normalizeDiaryImageName(fileName))
                true
            } catch (e: Exception) {
                appendSyncLog("image_download", false, "下载图片异常: ${e.message}")
                false
            }
        }

    private fun publishImage(
        file: File,
        name: String,
    ) {
        val destination = resolveDiaryImageFile(name)
        if (destination.exists()) {
            // Keep the old image intact until the replacement has been verified and copied.
            val temp = File.createTempFile("sync-", ".tmp", destination.parentFile)
            try {
                file.copyTo(temp, overwrite = true)
                if (!temp.renameTo(destination)) throw IOException("替换图片失败: $name")
            } finally {
                temp.delete()
            }
            return
        }
        val values =
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(
                    MediaStore.Downloads.MIME_TYPE,
                    when (name.substringAfterLast('.').lowercase()) {
                        "png" -> "image/png"
                        "webp" -> "image/webp"
                        else -> "image/jpeg"
                    },
                )
                put(MediaStore.Downloads.RELATIVE_PATH, diaryImagesRelativePath())
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        val resolver = application.contentResolver
        val uri =
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法创建图片: $name")
        try {
            val output = resolver.openOutputStream(uri) ?: throw IOException("无法写入图片: $name")
            output.use { out -> file.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) throw IOException("保存图片失败: $name")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private suspend fun syncImageUploads(
        key: javax.crypto.spec.SecretKeySpec,
        apiKey: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        val apiBaseUrl = remoteApiBaseUrl.first().trim()
        if (apiBaseUrl.isBlank() || apiKey.isBlank()) return 0

        val hashRequest =
            Request.Builder()
                .url("${apiBaseUrl.trimEnd('/')}/images/hashes")
                .addHeader("X-API-Key", apiKey)
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
        val hashesResponse =
            executeSync { hashRequest }.use { response ->
                if (!response.isSuccessful) throw IOException("读取图片列表失败: HTTP ${response.code}")
                gson.fromJson(response.body!!.charStream(), ImageHashListResponse::class.java)
            }

        val existing = mutableSetOf<String>()
        val diaryMap = database.diaryDao().getAllEntriesList().associateBy { it.uuid }
        val imagesToUpload = mutableListOf<Transfer>()
        val refsToUpsert = mutableListOf<DiaryImageRefItem>()

        for ((uuid, diary) in diaryMap) {
            for (imageNameOrPath in diary.imageUris) {
                val normalizedName = normalizeDiaryImageName(imageNameOrPath)
                val primaryFile = File(imageNameOrPath)
                val fallbackFile = resolveDiaryImageFile(normalizedName)
                val file =
                    when {
                        primaryFile.isFile -> primaryFile
                        fallbackFile.isFile -> fallbackFile
                        else -> null
                    } ?: continue

                val size = file.length()
                val modified = file.lastModified()
                if (size <= 0) throw IOException("图片为空: $normalizedName")
                val hash = imageHash(file)
                val ref = DiaryImageRefItem(uuid, normalizedName, hash, modified, size)
                refsToUpsert.add(ref)
                val offset = hashesResponse.offsets[hash] ?: 0L
                if (existing.add(hash) && offset != size) {
                    imagesToUpload.add(Transfer(ref, file, offset))
                }
            }
        }

        var uploadedCount = 0
        val totalImages = imagesToUpload.size
        onProgress(0, totalImages)

        for (batch in imageBatches(imagesToUpload)) {
            executeSync {
                Request.Builder()
                    .url("${apiBaseUrl.trimEnd('/')}/images/upload")
                    .addHeader("X-API-Key", apiKey)
                    .post(ImageUploadBody(batch, key))
                    .build()
            }.use { response ->
                if (!response.isSuccessful) {
                    throw IOException("图片上传失败: HTTP ${response.code}")
                }
            }
            uploadedCount += batch.count { it.last }
            onProgress(uploadedCount, totalImages)
        }

        for (batch in chunkBySize(refsToUpsert, maxUploadBatchBytes)) {
            val req = ImageRefsUpsertRequest(refs = batch)
            val json = gson.toJson(req)
            val request =
                Request.Builder()
                    .url("${apiBaseUrl.trimEnd('/')}/images/refs/upsert")
                    .addHeader("X-API-Key", apiKey)
                    .post(json.toRequestBody("application/json".toMediaType()))
                    .build()
            executeSync { request }.use { response ->
                if (!response.isSuccessful) {
                    val errorMsg = "图片引用更新失败: HTTP ${response.code}"
                    appendSyncLog("image_upload", false, errorMsg)
                    throw IOException(errorMsg)
                }
            }
        }

        return uploadedCount
    }

    private suspend fun syncImageDownloads(
        key: javax.crypto.spec.SecretKeySpec,
        apiKey: String,
        diaryUuid: String? = null,
        fileName: String? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Int =
        imageDownloadMutex.withLock {
            val base = remoteApiBaseUrl.first().trim().trimEnd('/')

            fun request(
                path: String,
                body: String,
            ) = Request.Builder()
                .url("$base/images/$path")
                .addHeader("X-API-Key", apiKey)
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()

            val refs =
                executeSync { request("refs", "{}") }.use { response ->
                    if (!response.isSuccessful) throw IOException("读取图片引用失败: HTTP ${response.code}")
                    gson.fromJson(response.body!!.charStream(), ImageRefsResponse::class.java).refs
                }.filter { diaryUuid == null || (it.diaryUuid == diaryUuid && it.fileName == fileName) }
            if (diaryUuid != null && refs.isEmpty()) throw IOException("未找到远程图片: $fileName")
            val missing =
                refs.distinctBy { it.fileName }.filter {
                    require(
                        it.fileName.isNotBlank() && it.fileName !in listOf(".", "..") &&
                            normalizeDiaryImageName(it.fileName) == it.fileName,
                    )
                    val local = resolveDiaryImageFile(it.fileName)
                    !local.isFile || local.length() != it.size || imageHash(local) != it.hash
                }.groupBy { it.hash }
            val transfers =
                missing.map { (hash, group) ->
                    require(hash.matches(Regex("[0-9a-f]{64}")))
                    val file = File(application.cacheDir, "$hash.part")
                    Transfer(group.first(), file, resumeOffset(file, group.first().size))
                }
            val total = missing.values.sumOf { it.size }
            var done = 0

            fun publish(transfer: Transfer) {
                for (ref in missing.getValue(transfer.ref.hash)) {
                    publishImage(transfer.file, ref.fileName)
                    done++
                }
                transfer.file.delete()
                onProgress(done, total)
            }
            onProgress(0, total)
            transfers.filter { it.start == it.ref.size }.forEach(::publish)
            for (batch in imageBatches(transfers)) {
                executeSync { request("fetch", gson.toJson(batch)) }.use { response ->
                    if (!response.isSuccessful) throw IOException("下载图片失败: HTTP ${response.code}")
                    receiveImages(response.body!!.source(), batch, key)
                }
                batch.filter { it.last }.forEach { publish(it.transfer) }
            }
            done
        }

    private fun setUploadProgress(
        inProgress: Boolean,
        percent: Int,
        message: String,
    ) {
        _uploadProgress.value = SyncProgressState(inProgress, percent.coerceIn(0, 100), message)
    }

    private fun setDownloadProgress(
        inProgress: Boolean,
        percent: Int,
        message: String,
    ) {
        _downloadProgress.value = SyncProgressState(inProgress, percent.coerceIn(0, 100), message)
    }

    /** Shared OkHttpClient instance – creating one per call wastes connections and threads. */
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    private fun <T> chunkBySize(
        items: List<T>,
        maxBytes: Int,
    ): List<List<T>> {
        if (items.isEmpty()) return emptyList()
        val batches = mutableListOf<MutableList<T>>()
        var current = mutableListOf<T>()
        var currentBytes = 0
        for (item in items) {
            val size = gson.toJson(item).toByteArray(Charsets.UTF_8).size
            if (current.isNotEmpty() && currentBytes + size > maxBytes) {
                batches.add(current)
                current = mutableListOf()
                currentBytes = 0
            }
            current.add(item)
            currentBytes += size
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    // The backend shares a burst of 10 requests across all sync endpoints.
    private suspend fun executeSync(buildRequest: () -> Request): okhttp3.Response {
        var retries = 0
        while (true) {
            val request = buildRequest()
            val call = httpClient.newCall(request)
            // A 30 MiB batch can take several minutes over a slow mobile link.
            if (request.body is ImageUploadBody || request.url.encodedPath.endsWith("/images/fetch")) {
                call.timeout().clearTimeout()
            }
            val response = call.execute()
            if (response.code != 429 || retries >= 3) return response
            val seconds = response.header("Retry-After")?.toLongOrNull() ?: 2L
            response.close()
            kotlinx.coroutines.delay(seconds.coerceIn(2L, 60L) * 1000L + 100L)
            retries++
        }
    }

    private suspend fun sendUploadBatch(
        apiBaseUrl: String,
        apiKey: String,
        diaries: List<DiarySyncItem>,
        todos: List<TodoSyncItem>,
        periods: List<PeriodSyncItem>,
        images: List<DiaryImageSyncItem>,
        products: List<ProductSyncItem> = emptyList(),
    ): SyncUploadResponse? {
        val requestBody =
            SyncUploadRequest(
                diaries = diaries,
                todos = todos,
                periods = periods,
                images = images,
                products = products,
            )
        val json = gson.toJson(requestBody)
        val request =
            Request.Builder()
                .url("${apiBaseUrl.trimEnd('/')}/sync/upload")
                .addHeader("X-API-Key", apiKey)
                .post(json.toRequestBody("application/json".toMediaType()))
                .build()

        return executeSync { request }.use { response ->
            val body = response.body?.string() ?: ""
            val parsed =
                runCatching { gson.fromJson(body, SyncUploadResponse::class.java) }.getOrNull()
            if (!response.isSuccessful) {
                parsed ?: SyncUploadResponse(
                    ok = false,
                    message = "上传失败: ${response.code}",
                    counts = SyncCounts(0, 0, 0, 0),
                )
            } else {
                parsed ?: SyncUploadResponse(
                    ok = true,
                    message = "ok",
                    counts = SyncCounts(diaries.size, todos.size, periods.size, images.size),
                )
            }
        }
    }

    private suspend fun appendSyncLog(
        action: String,
        success: Boolean,
        message: String,
    ) {
        val now = System.currentTimeMillis()
        dataStore.edit { settings ->
            val json = settings[PreferencesKeys.SYNC_LOGS] ?: "[]"
            val type = object : TypeToken<List<SyncLogEntry>>() {}.type
            val current =
                runCatching { gson.fromJson<List<SyncLogEntry>>(json, type) }
                    .getOrDefault(emptyList())
            val filtered = current.filter { now - it.timestamp <= maxSyncLogAgeMs }.toMutableList()
            filtered.add(SyncLogEntry(now, action, success, message))
            val trimmed =
                if (filtered.size > maxSyncLogs) {
                    filtered.takeLast(maxSyncLogs)
                } else {
                    filtered
                }
            settings[PreferencesKeys.SYNC_LOGS] = gson.toJson(trimmed)
        }
    }

    private fun fetchRemoteMeta(
        apiBaseUrl: String,
        apiKey: String,
    ): SyncMetaResponse? {
        return try {
            val request =
                Request.Builder()
                    .url("${apiBaseUrl.trimEnd('/')}/sync/meta")
                    .addHeader("X-API-Key", apiKey)
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                gson.fromJson(body, SyncMetaResponse::class.java)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun exportSyncLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val logs = syncLogs.first()
                if (logs.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(application, "暂无同步日志可导出", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val sdf =
                    java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault())
                val fileName = "syezw_sync_logs_${sdf.format(java.util.Date())}.txt"
                val builder = StringBuilder()
                val lineSdf =
                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                for (entry in logs) {
                    val ts = lineSdf.format(java.util.Date(entry.timestamp))
                    builder.append("[").append(ts).append("] ")
                        .append(entry.action).append(" ")
                        .append(if (entry.success) "OK" else "FAIL")
                        .append(" - ").append(entry.message)
                        .append("\n")
                }
                val values =
                    ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                val uri =
                    application.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values,
                    )
                if (uri == null) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(application, "导出失败：无法创建文件", Toast.LENGTH_LONG)
                            .show()
                    }
                    return@launch
                }
                application.contentResolver.openOutputStream(uri)?.use { output ->
                    output.write(builder.toString().toByteArray(Charsets.UTF_8))
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(application, "同步日志已导出到下载目录", Toast.LENGTH_LONG)
                        .show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(application, "导出失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

class SettingsViewModelFactory(
    private val application: Application,
    private val database: AppDatabase,
    private val dataStore: DataStore<Preferences>,
    private val settingsManager: SettingsManager,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return SettingsViewModel(
                application,
                database,
                dataStore,
                settingsManager,
            ) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
