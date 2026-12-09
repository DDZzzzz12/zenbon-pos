/**
 * Backup and restore of the whole installation on the engine-neutral archive (database framework spec §7).
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to application/problem+json.
 * I/O failures are wrapped as PosException(INTERNAL_ERROR, InternalServerError, ..., cause = e).
 */
package org.example.project.features.backup.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.BackupConfigJson
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.RestoredPathPolicy
import org.example.project.core.config.TimezoneConfig
import org.example.project.core.config.restoredPathNeedsReview
import org.example.project.core.domain.dto.backup.BackupRestoreDto
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.BackupCopyPathRules
import org.example.project.db.Transactor
import org.example.project.db.archive.ArchiveRefusal
import org.example.project.db.archive.BackupEngine
import org.example.project.db.archive.RestoreSteps
import org.example.project.features.backup.domain.service.BackupRestoreService
import org.example.project.features.backup.domain.service.PostRestoreHook
import org.example.project.features.backup.domain.service.RestoredPathReviewService
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.BackupUtils
import org.example.project.utils.FileSystemUtils
import org.example.project.utils.OsUtils
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Backup and restore service. The tables are the [BackupEngine]'s (Postgres `COPY`, SQLite batched inserts, one
 * canonical CSV per table plus a manifest); the container ([ArchiveZip]), the documents folder, the pre-restore
 * safety backup, the restored-path review and the post-restore hooks are this class's.
 *
 * Backup ZIP structure:
 * ```
 * pos_backup_YYYYMMDD_HHmmss.zip
 * ├── data/<table>.csv    (one canonical CSV per table)
 * ├── files/...           (the document storage folder)
 * └── metadata.json       (date, versions, table list, documents root, manifest)
 * ```
 *
 * @param configRepository Repository for shop configuration settings
 * @param postRestoreHooks Run one after another after the restore commits; each failure is logged at ERROR, never thrown.
 *   Unordered: Koin's `getAll` returns map iteration order, not declaration order (`KoinGetAllOrderTest`),
 *   so a second hook that must run before or after another needs an explicit order key on the port.
 * @param restoredPathReview Told about every stored backup path, so a pending post-restore review
 *   entry is resolved (or shows the new path) when the operator replaces the restored one
 */
class BackupRestoreServiceImpl(
    private val configRepository: ConfigurationRepository,
    private val tx: Transactor,
    private val configManager: IShopConfigurationManager,
    private val backupEngine: BackupEngine,
    private val appDataDirectory: () -> String = { OsUtils.getAppDataDirectory() },
    private val restoredPathReview: RestoredPathReviewService =
        RestoredPathReviewServiceImpl(configRepository, tx, configManager, appDataDirectory),
    private val postRestoreHooks: List<PostRestoreHook>,
    private val seederProvider: () -> org.example.project.features.scheduler.data.service.BuiltInJobsSeeder,
) : BackupRestoreService {
    private val logger = LoggerFactory.getLogger(BackupRestoreServiceImpl::class.java)
    private val dateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE_TIME

    override suspend fun createBackup(request: BackupRestoreDto.CreateBackupRequestDto?): ByteArray {
        logger.info("createBackup: starting JDBC-based database backup")
        val backupData =
            try {
                executeBackupToBytes()
            } catch (e: PosException) {
                throw e
            } catch (e: IOException) {
                throw backupIoFailed("ZIP write failed: ${e.message}", e)
            } catch (e: Exception) {
                throw backupIoFailed("Backup failed: ${e.message}", e)
            }
        logger.info("createBackup: backup created size={} bytes", backupData.size)
        updateLastBackupTimestamp()
        return backupData
    }

    override suspend fun restoreBackup(backupData: ByteArray): BackupRestoreDto.RestoreResultDto {
        logger.warn("restoreBackup: starting restore from ZIP archive - THIS WILL REPLACE ALL DATA")
        val outcome =
            try {
                executeRestore(ByteArrayInputStream(backupData))
            } catch (e: PosException) {
                throw e
            } catch (e: IOException) {
                throw restoreFailed("ZIP read failed: ${e.message}", e)
            } catch (e: Exception) {
                throw restoreFailed("Restore failed: ${e.message}", e)
            }
        return restoreResult(outcome, source = null)
    }

    override suspend fun restoreBackup(backupFile: File): BackupRestoreDto.RestoreResultDto {
        logger.warn("restoreBackup: starting restore from file - THIS WILL REPLACE ALL DATA")
        val outcome =
            try {
                executeRestore(FileInputStream(backupFile))
            } catch (e: PosException) {
                throw e
            } catch (e: IOException) {
                throw restoreFailed("ZIP read failed: ${e.message}", e)
            } catch (e: Exception) {
                throw restoreFailed("Restore failed: ${e.message}", e)
            }
        return restoreResult(outcome, source = null)
    }

    override suspend fun getMaxUploadBytes(): Long = configManager.getBackupMaxUploadBytes()

    override suspend fun getBackupConfig(shopId: Long): BackupRestoreDto.BackupConfigDto =
        BackupRestoreDto.BackupConfigDto(
            defaultBackupPath = configManager.getDefaultBackupPath(),
            lastBackupAt = configManager.getLastBackupAt(),
            autoEnabled = configManager.getBackupAutoEnabled(),
            cadence = configManager.getBackupCadence(),
            retentionCount = configManager.getBackupRetentionCount(),
            runHour = configManager.getBackupRunHour(),
            maxUploadBytes = configManager.getBackupMaxUploadBytes(),
            copyTo = configManager.getBackupCopyTarget(),
            copyRetentionCount = configManager.getBackupCopyRetentionCount(),
            lastCopyAt = configManager.getLastBackupCopyAt(),
            lastCopyStatus = configManager.getLastBackupCopyStatus(),
            lastCopyError = configManager.getLastBackupCopyError(),
        )

    override suspend fun updateBackupConfig(
        shopId: Long,
        config: BackupRestoreDto.UpdateBackupConfigDto,
    ): BackupRestoreDto.BackupConfigDto {
        try {
            config.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "invalid format")
        }
        requireCopyTargetOutsideBackupFolder(config)
        // Before anything is stored, like the DATEV export path (SET-05): an absolute path naming a
        // writable (or creatable) directory, never a file and never relative to the working directory.
        config.defaultBackupPath?.let { FileSystemUtils.ensureAbsoluteWritableDirectory(it) }

        val response =
            tx.run(write = true) {
                val existingJson = configRepository.getSetting(shopId, ConfigKey.BACKUP_CONFIG.key) as? JsonObject
                val updatedJson = BackupConfigJson.updated(existingJson, config)

                configRepository.setSetting(
                    shopId = shopId,
                    configKey = ConfigKey.BACKUP_CONFIG,
                    value = Json.encodeToString(JsonObject.serializer(), updatedJson),
                )

                BackupConfigJson.toDto(updatedJson)
            }

        configManager.refreshConfiguration()
        restoredPathReview.onPathConfigured(RestoredPathSetting.BACKUP_PATH, config.defaultBackupPath.orEmpty())
        restoredPathReview.onPathConfigured(RestoredPathSetting.BACKUP_COPY_PATH, config.copyTo?.path.orEmpty())
        seederProvider().seedBackup()
        return response
    }

    /** The copy target must not be the local backup folder (or inside it), including the unset default. */
    private suspend fun requireCopyTargetOutsideBackupFolder(config: BackupRestoreDto.UpdateBackupConfigDto) {
        val target = config.copyTo?.path ?: return
        val folder =
            config.defaultBackupPath
                ?: RestoredPathPolicy.defaultPath(RestoredPathSetting.BACKUP_PATH, appDataDirectory())
        if (BackupCopyPathRules.isSameOrInside(target, folder)) {
            throw validationFailed("copyTo.path: must not be inside the backup folder ($folder)")
        }
    }

    /**
     * Creates a pre-restore safety backup when the database holds business data (a row in any [BusinessDataProbe.TABLES]
     * table: orders, bills, Kassenbuch, vouchers, documents, ...), not only when it holds orders.
     * The file is named `pre-restore_<timestamp>.zip` (`_2`, `_3`, ... when that name is taken) so the scheduler's
     * prune skips it. Runs only after the archive passed [refuseBeforeSafetyBackup], so a refused restore writes none.
     * If the safety backup fails, the restore is aborted — caller never sees a half-state.
     */
    private suspend fun createSafetyBackupIfNeeded() {
        val populated = BusinessDataProbe.firstTableWithData(backupEngine)
        if (populated == null) {
            logger.info("createSafetyBackupIfNeeded: skipping (no business data found)")
            return
        }
        logger.info("createSafetyBackupIfNeeded: business data found in {}", populated)

        val savePath =
            getDefaultBackupPath()
                ?: throw validationFailed(
                    "Cannot create pre-restore safety backup: BACKUP_CONFIG.defaultBackupPath is not set",
                )
        requireBackupTargetReviewed(savePath, "Pre-restore safety backup")
        val saveDir = File(savePath)
        if (!saveDir.exists()) {
            saveDir.mkdirs()
        }
        if (!saveDir.isDirectory || !saveDir.canWrite()) {
            throw validationFailed("Pre-restore safety backup path not writable: $savePath")
        }

        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        // Reserved, never overwritten: two restores in the same second used to write one file (QA rt65 F8).
        val safetyFile = BackupArchiveNames.reserveSafety(saveDir, timestamp)
        logger.warn("createSafetyBackupIfNeeded: writing safety backup to {}", safetyFile.absolutePath)
        try {
            executeBackupToFile(safetyFile)
        } catch (e: PosException) {
            throw e
        } catch (e: IOException) {
            throw backupIoFailed("Pre-restore safety backup failed: ${e.message}", e)
        } catch (e: Exception) {
            throw backupIoFailed("Pre-restore safety backup failed: ${e.message}", e)
        }
        logger.info("createSafetyBackupIfNeeded: safety backup written ({} bytes)", safetyFile.length())
    }

    /**
     * Updates the lastBackupAt timestamp in configuration after successful backup.
     * Non-critical: failures are logged but never propagated (don't fail the backup).
     */
    private suspend fun updateLastBackupTimestamp() {
        try {
            tx.run(write = true) {
                val shopId = 1L

                val existingJson = configRepository.getSetting(shopId, ConfigKey.BACKUP_CONFIG.key) as? JsonObject

                // Preserve all existing fields; only overwrite lastBackupAt.
                val updatedJson =
                    buildJsonObject {
                        existingJson?.forEach { (k, v) -> if (k != "lastBackupAt") put(k, v) }
                        // A UTC instant, as BackupJobExecutor writes it: the back office converts an instant to
                        // the viewer's time and shows a zoneless value as it is (QA rt74 N1).
                        put("lastBackupAt", Instant.now().toString())
                    }

                configRepository.setSetting(
                    shopId = shopId,
                    configKey = ConfigKey.BACKUP_CONFIG,
                    value = Json.encodeToString(JsonObject.serializer(), updatedJson),
                )
            }
        } catch (e: Exception) {
            logger.warn("updateLastBackupTimestamp: failed (non-critical)", e)
        }
    }

    override suspend fun createBackupToServer(request: BackupRestoreDto.CreateBackupToServerRequestDto): BackupRestoreDto.BackupToServerResultDto {
        logger.info("createBackupToServer: starting JDBC-based database backup to server")

        val savePath = request.savePath ?: getDefaultBackupPath()
        if (savePath.isNullOrBlank()) {
            throw validationFailed("savePath is required")
        }
        requireBackupTargetReviewed(savePath, "Backup to server")

        val saveDir = File(savePath)
        try {
            if (!saveDir.exists()) {
                saveDir.mkdirs()
            }
        } catch (e: SecurityException) {
            throw backupIoFailed("Cannot create save directory: ${e.message}", e)
        }
        if (!saveDir.isDirectory || !saveDir.canWrite()) {
            throw validationFailed("savePath must be a writable directory: $savePath")
        }

        val timestamp =
            LocalDateTime.now().format(
                DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"),
            )
        val backupFile = BackupArchiveNames.reserve(saveDir, timestamp)

        logger.debug("createBackupToServer: creating backup to path={}", backupFile.absolutePath)

        try {
            executeBackupToFile(backupFile)
        } catch (e: PosException) {
            throw e
        } catch (e: IOException) {
            throw backupIoFailed("ZIP write failed for ${backupFile.absolutePath}: ${e.message}", e)
        } catch (e: Exception) {
            throw backupIoFailed("Backup to file failed: ${e.message}", e)
        }

        val fileSize = backupFile.length()
        val createdAt = LocalDateTime.now().format(dateTimeFormatter)

        logger.info(
            "createBackupToServer: backup saved path={}, size={} bytes",
            backupFile.absolutePath,
            fileSize,
        )

        updateLastBackupTimestamp()

        return BackupRestoreDto.BackupToServerResultDto(
            success = true,
            filePath = backupFile.absolutePath,
            filename = backupFile.name,
            sizeBytes = fileSize,
            createdAt = createdAt,
        )
    }

    override suspend fun restoreFromServerFile(filePath: String): BackupRestoreDto.RestoreResultDto {
        logger.warn("restoreFromServerFile: starting database restore from file={}", filePath)

        val backupFile = File(filePath)
        if (!backupFile.exists() || !backupFile.canRead()) {
            throw backupNotFound(filePath)
        }

        val outcome =
            try {
                executeRestore(FileInputStream(backupFile))
            } catch (e: PosException) {
                throw e
            } catch (e: IOException) {
                throw restoreFailed("ZIP read failed for $filePath: ${e.message}", e)
            } catch (e: Exception) {
                throw restoreFailed("Restore from $filePath failed: ${e.message}", e)
            }
        return restoreResult(outcome, source = filePath)
    }

    /**
     * The restore's response. When the restored config carried folder paths of another
     * installation the message says so and lists them, so an operator driving the API sees that
     * exports and backups to those paths are paused until reviewed.
     */
    private fun restoreResult(
        outcome: RestoreOutcome,
        source: String?,
    ): BackupRestoreDto.RestoreResultDto {
        val restoredAt = LocalDateTime.now().format(dateTimeFormatter)
        val base = if (outcome.filesRestored) "Database and files restored successfully" else "Database restored successfully"
        val withSource = if (source != null) "$base from $source" else base
        val review = RestoredPathPolicy.toDtos(outcome.pathsNeedingReview, appDataDirectory())
        val message =
            if (review.isEmpty()) {
                withSource
            } else {
                "$withSource. Restored paths need review before exports and backups write there: " +
                    review.joinToString("; ") { "${it.setting}=${it.configuredPath}" }
            }
        logger.info(
            "restore: completed at {}, source={}, filesRestored={}, pathsNeedingReview={}",
            restoredAt,
            source ?: "upload",
            outcome.filesRestored,
            outcome.pathsNeedingReview.keys,
        )
        return BackupRestoreDto.RestoreResultDto(
            success = true,
            message = message,
            restoredAt = restoredAt,
            restoredPathsNeedingReview = review,
        )
    }

    override suspend fun listDirectory(path: String?): BackupRestoreDto.DirectoryListingDto {
        val targetPath = path ?: System.getProperty("user.home") ?: "/"
        val directory = File(targetPath)

        if (!directory.exists() || !directory.isDirectory) {
            throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Directory not found: $targetPath",
            )
        }

        val entries = mutableListOf<BackupRestoreDto.DirectoryEntryDto>()

        if (path == null || targetPath == System.getProperty("user.home")) {
            BackupUtils.getExternalDrives().forEach { (name, drivePath) ->
                val driveDir = File(drivePath)
                entries.add(
                    BackupRestoreDto.DirectoryEntryDto(
                        name = name,
                        path = drivePath,
                        isDirectory = true,
                        isReadable = driveDir.canRead(),
                        isWritable = driveDir.canWrite(),
                    ),
                )
            }
        }

        try {
            directory
                .listFiles()
                ?.filter { file ->
                    file.isDirectory &&
                        !file.name.startsWith(".") &&
                        !BackupUtils.isTseDevice(file)
                }?.sortedBy { it.name.lowercase() }
                ?.forEach { file ->
                    entries.add(
                        BackupRestoreDto.DirectoryEntryDto(
                            name = file.name,
                            path = file.absolutePath,
                            isDirectory = file.isDirectory,
                            isReadable = file.canRead(),
                            isWritable = file.canWrite(),
                        ),
                    )
                }
        } catch (e: SecurityException) {
            logger.error("listDirectory: access denied path={}", path, e)
            throw PosException(
                PosErrorCode.INTERNAL_ERROR,
                HttpStatusCode.Forbidden,
                "Access denied listing directory: $targetPath",
                cause = e,
            )
        }

        return BackupRestoreDto.DirectoryListingDto(
            currentPath = directory.absolutePath,
            parentPath = directory.parentFile?.absolutePath,
            entries = entries,
            canWrite = directory.canWrite(),
        )
    }

    override suspend fun listBackups(directory: String?): BackupRestoreDto.BackupListDto {
        val targetDir =
            directory ?: getDefaultBackupPath() ?: System.getProperty("user.home")
                ?: throw backupIoFailed("Cannot resolve a directory to scan for backups")
        val dir = File(targetDir)

        if (!dir.exists() || !dir.isDirectory) {
            return BackupRestoreDto.BackupListDto(
                backups = emptyList(),
                directory = targetDir,
            )
        }

        val backups =
            try {
                dir
                    .listFiles { file ->
                        file.isFile && (file.name.endsWith(".zip") || file.name.endsWith(".dump"))
                    }?.sortedByDescending { it.lastModified() }
                    ?.map { file ->
                        BackupRestoreDto.BackupFileDto(
                            filename = file.name,
                            filePath = file.absolutePath,
                            sizeBytes = file.length(),
                            createdAt =
                                LocalDateTime
                                    .ofInstant(
                                        java.time.Instant.ofEpochMilli(file.lastModified()),
                                        java.time.ZoneId.systemDefault(),
                                    ).format(dateTimeFormatter),
                        )
                    } ?: emptyList()
            } catch (e: SecurityException) {
                throw backupIoFailed("Access denied listing backups in $targetDir: ${e.message}", e)
            }

        return BackupRestoreDto.BackupListDto(
            backups = backups,
            directory = targetDir,
        )
    }

    /**
     * Refuses a backup into the restored backup folder of another installation while it awaits
     * review. Only that folder (and anything beneath it) is refused — an operator who explicitly
     * picks a different folder is not blocked by an unrelated pending path.
     */
    private suspend fun requireBackupTargetReviewed(
        savePath: String,
        operation: String,
    ) {
        val pending = configManager.getRestoredPathsPendingReview()[RestoredPathSetting.BACKUP_PATH] ?: return
        if (RestoredPathPolicy.isWithin(savePath, pending)) {
            throw restoredPathNeedsReview(RestoredPathSetting.BACKUP_PATH, pending, operation)
        }
    }

    /**
     * Gets the default backup path from cached shop configuration.
     */
    private suspend fun getDefaultBackupPath(): String? = configManager.getDefaultBackupPath()

    // ========================================================================
    // Archive (engine-neutral, spec §7): the container here, the tables in the BackupEngine
    // ========================================================================

    private suspend fun executeBackupToBytes(): ByteArray {
        val bytes = ByteArrayOutputStream()
        writeArchive(bytes)
        return bytes.toByteArray()
    }

    private suspend fun executeBackupToFile(file: File) {
        FileOutputStream(file).use { writeArchive(it) }
    }

    private suspend fun writeArchive(out: java.io.OutputStream) {
        val written = ArchiveZip.write(out, backupEngine, configManager.getDocumentStoragePath())
        logger.info(
            "writeArchive: {} tables, {} document files, schema version {}",
            written.manifest.tables.size,
            written.fileCount,
            written.manifest.schemaVersion,
        )
    }

    /**
     * Reads the archive and refuses it where the engine would ([refuseBeforeSafetyBackup]), writes the pre-restore
     * safety backup, then lets the [BackupEngine] replace every row in one transaction. In that transaction, after
     * the load, the restored paths of another installation are paused ([RestoredPathReviewStep]), a blank restored
     * backup folder keeps this installation's ([RestoredBackupFolderStep]) and legacy absolute document paths into
     * the archive's storage root are made relative ([RestoredDocumentPaths]). After the commit: the post-restore
     * hooks, the configuration reload and the document files.
     */
    private suspend fun executeRestore(inputStream: java.io.InputStream): RestoreOutcome {
        val archive =
            try {
                ArchiveZip.read(inputStream)
            } catch (e: ArchiveZip.InvalidArchive) {
                throw backupValidationFailed(e.message ?: "unreadable archive")
            }
        refuseBeforeSafetyBackup(archive)
        createSafetyBackupIfNeeded()
        logger.info(
            "executeRestore: restoring backup from date={}, tableCount={}, schemaVersion={}, manifest={}",
            archive.backupDate,
            archive.tables.size,
            archive.schemaVersion,
            archive.manifest != null,
        )
        var pathsNeedingReview: Map<RestoredPathSetting, String> = emptyMap()
        val appData = appDataDirectory()
        // Before the restore transaction opens: the steps run on its connection with every table locked, and the
        // shop-timezone lookup behind currentTimeStamp() reads shop_info on a second pool connection when its cache is
        // cold, which would wait on that lock forever (a fresh install's setup restore hung there).
        val restoredAt = currentTimeStamp()
        val backupFolder = backupFolderToKeep(appData)
        val steps =
            RestoreSteps { driver, kind ->
                pathsNeedingReview = RestoredPathReviewStep.apply(driver, kind, appData, restoredAt)
                // After the review step: the kept folder is this installation's own and is never put under review.
                RestoredBackupFolderStep.apply(driver, kind, backupFolder)
                // The archive's files are extracted under THIS installation's storage root; legacy
                // absolute rows into the original root would otherwise miss them.
                RestoredDocumentPaths.apply(driver, archive.documentStoragePath)
            }
        try {
            backupEngine.restore(archive, steps)
        } catch (e: ArchiveRefusal.LoadMismatch) {
            throw restoreFailed(e.message ?: "the loaded data does not match the backup", e)
        } catch (e: ArchiveRefusal) {
            throw backupValidationFailed(e.message ?: "refused")
        } catch (e: PostgresBackupEngine.StagingFailed) {
            logger.error("executeRestore: the archive could not be migrated; nothing was restored", e)
            throw restoreFailed(
                "the backup (database version ${e.version}) could not be upgraded to this version, " +
                    "so nothing was restored and the database is unchanged. Cause: ${e.rootMessage()}",
                e,
            )
        }

        // The restore replaced shop_info, so a cached shop timezone (the pre-restore install's, or the system zone
        // a fresh install answered with above) no longer holds.
        TimezoneConfig.clearCache()

        // The archive's KASSEN_MELDUNG_CONFIG names the software that WROTE it, not the one running.
        // Boot rewrites it, but a restore into a running server has no boot after it, so the next
        // Z-Bon froze the archive's version into its Stamm_Kassen snapshot (QA emu21 FAIL-D).
        runPostRestoreHooks()

        // The cache still holds the pre-restore configuration. Reload it before the files are
        // written, so they land where the restored config (and its review state) says documents
        // live — a document path awaiting review resolves to this installation's default.
        configManager.refreshConfiguration()

        val filesRestored = archive.files.isNotEmpty()
        if (filesRestored) {
            restoreFiles(archive.files)
        }
        return RestoreOutcome(filesRestored, pathsNeedingReview)
    }

    /**
     * The refusals the engine raises before it touches anything (no manifest, another schema version), checked before
     * the safety backup, so a refused restore writes none (QA rt65 F8). Mapped like the engine's own refusal.
     */
    private suspend fun refuseBeforeSafetyBackup(archive: ReadArchive) {
        try {
            backupEngine.checkRestorable(archive)
        } catch (e: ArchiveRefusal) {
            throw backupValidationFailed(e.message ?: "refused")
        }
    }

    /**
     * What a restored blank backup folder becomes ([RestoredBackupFolderStep]): this installation's folder, unless it
     * is itself a restored folder still awaiting review, else this installation's default `<appData>/backups`. Read
     * before the restore transaction opens, which holds every table.
     */
    private suspend fun backupFolderToKeep(appData: String): String {
        val current = getDefaultBackupPath()?.takeIf { it.isNotBlank() }
        val pending = configManager.getRestoredPathsPendingReview()[RestoredPathSetting.BACKUP_PATH]
        return current?.takeUnless { pending != null && RestoredPathPolicy.isWithin(it, pending) }
            ?: RestoredPathPolicy.storedDefault(RestoredPathSetting.BACKUP_PATH, appData)
    }

    /**
     * Runs every [PostRestoreHook] against the just-committed data. A failure is logged at ERROR,
     * not thrown: the restore itself is committed and reporting it as failed would be false. One
     * hook failing does not stop the next.
     */
    internal suspend fun runPostRestoreHooks() {
        postRestoreHooks.forEach { hook ->
            try {
                hook.afterRestoreCommitted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(
                    "executeRestore: post-restore hook ${hook::class.qualifiedName ?: hook.toString()} failed — the restore is " +
                        "committed; restart the server so the hook's follow-up work runs",
                    e,
                )
            }
        }
    }

    private fun Throwable.rootMessage(): String = generateSequence(this) { it.cause }.last().message ?: toString()

    private data class RestoreOutcome(
        val filesRestored: Boolean,
        val pathsNeedingReview: Map<RestoredPathSetting, String>,
    )

    /**
     * Restores document storage files from the backup.
     *
     * Clears the existing document storage directory and extracts all backed-up
     * files, preserving directory structure. Called after DB restore commits
     * successfully so that files are only touched when the DB is consistent.
     */
    private suspend fun restoreFiles(fileDataMap: Map<String, ByteArray>) {
        val documentStoragePath = configManager.getDocumentStoragePath()
        val storageDir = File(documentStoragePath)

        logger.info(
            "restoreFiles: restoring fileCount={} files to {}",
            fileDataMap.size,
            storageDir.absolutePath,
        )

        try {
            if (storageDir.exists()) {
                storageDir.deleteRecursively()
                logger.debug("restoreFiles: cleared existing document storage directory")
            }

            var restoredCount = 0
            for ((relativePath, data) in fileDataMap) {
                val targetFile = File(storageDir, relativePath)
                targetFile.parentFile?.mkdirs()
                targetFile.writeBytes(data)
                restoredCount++
            }

            logger.info("restoreFiles: restored restoredCount={} files successfully", restoredCount)
        } catch (e: Exception) {
            logger.error("restoreFiles: failed to restore files (DB restore was successful)", e)
            throw restoreFailed(
                "Database restored successfully but file restore failed: ${e.message}",
                e,
            )
        }
    }

    // ========================================================================
    // PosException helpers
    // ========================================================================

    private fun backupNotFound(path: String) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Backup file not found: $path",
        )

    private fun backupValidationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            "Backup validation failed: $msg",
        )

    private fun backupIoFailed(
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.INTERNAL_ERROR,
        HttpStatusCode.InternalServerError,
        "Backup I/O failed: $msg",
        cause = cause,
    )

    private fun restoreFailed(
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.INTERNAL_ERROR,
        HttpStatusCode.InternalServerError,
        "Restore failed: $msg",
        cause = cause,
    )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
