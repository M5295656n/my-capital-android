package ru.mycapital.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionMethod
import java.io.File

/** Unencrypted ZIP backup. Legacy AES-256 backups remain supported during restore. */
object PortfolioBackup {
    private const val DATABASE_FILE = "my_capital.db"
    private const val BACKUP_ENTRY = "my_capital.db"
    private const val MANIFEST_ENTRY = "manifest.txt"
    private const val MIN_SUPPORTED_DATABASE_VERSION = 14
    private const val MAX_DATABASE_ENTRY_BYTES = 256L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 64L * 1024L
    private const val MAX_ARCHIVE_BYTES = 256L * 1024L * 1024L

    data class BackupInfo(val databaseVersion: Int, val databaseBytes: Long)

    fun export(context: Context, destination: Uri): BackupInfo {
        val tempDb = File.createTempFile("mycapital-backup-", ".db", context.cacheDir)
        val tempArchive = File.createTempFile("mycapital-backup-", ".zip", context.cacheDir)
        val manifest = File.createTempFile("mycapital-manifest-", ".txt", context.cacheDir)
        try {
            val version = PortfolioDatabase.withBackupSnapshot {
                createConsistentSnapshot(PortfolioDatabase.getInstance(context), tempDb)
            }
            val zip = ZipFile(tempArchive)
            try {
                manifest.writeText(
                    "MyCapital backup\nformat=3\ndatabaseVersion=$version\ncreatedAt=${System.currentTimeMillis()}\nencryption=none\n",
                    Charsets.UTF_8
                )
                val parameters = ZipParameters().apply {
                    compressionMethod = CompressionMethod.DEFLATE
                    isEncryptFiles = false
                }
                zip.addFile(manifest, parameters.apply { fileNameInZip = MANIFEST_ENTRY })
                zip.addFile(tempDb, parameters.apply { fileNameInZip = BACKUP_ENTRY })
            } finally {
                manifest.delete()
            }
            check(tempArchive.length() in 1..MAX_ARCHIVE_BYTES) {
                "Размер резервной копии превышает допустимый предел."
            }
            context.contentResolver.openOutputStream(destination, "w")?.use { output ->
                tempArchive.inputStream().use { it.copyTo(output) }
            } ?: error("Не удалось записать файл резервной копии.")
            return BackupInfo(version, tempDb.length())
        } finally {
            tempDb.delete()
            tempArchive.delete()
            manifest.delete()
        }
    }

    internal fun createConsistentSnapshot(database: PortfolioDatabase, destination: File): Int {
        val liveDatabase = database.openHelper.writableDatabase
        val sqliteVersion = liveDatabase.query("SELECT sqlite_version()").use { cursor ->
            check(cursor.moveToFirst()) { "Не удалось определить версию SQLite." }
            cursor.getString(0)
        }
        val versionParts = sqliteVersion.split(".").mapNotNull { it.toIntOrNull() }
        val supportsVacuumInto = versionParts.size >= 2 &&
            (versionParts[0] > 3 || (versionParts[0] == 3 && versionParts[1] >= 27))
        check(supportsVacuumInto) {
            "Для согласованной резервной копии требуется SQLite 3.27 или новее. Текущая версия: $sqliteVersion."
        }
        check(!destination.exists() || destination.delete()) {
            "Не удалось подготовить временный файл резервной копии."
        }
        val escapedPath = destination.absolutePath.replace("'", "''")
        liveDatabase.execSQL("VACUUM INTO '$escapedPath'")
        check(destination.isFile && destination.length() > 0L) {
            "SQLite не создала файл резервной копии."
        }
        return validateDatabase(destination)
    }

    fun restore(context: Context, sourceUri: Uri, password: CharArray? = null): BackupInfo {
        val archive = File(context.cacheDir, "mycapital-restore-${System.currentTimeMillis()}.zip")
        val extractDir = File(context.cacheDir, "mycapital-restore-${System.currentTimeMillis()}")
        val tempDb = File(extractDir, BACKUP_ENTRY)
        try {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                archive.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= MAX_ARCHIVE_BYTES) { "Размер архива превышает допустимый предел." }
                        output.write(buffer, 0, count)
                    }
                }
            } ?: error("Не удалось открыть архив.")
            check(archive.length() in 1..MAX_ARCHIVE_BYTES) { "Размер архива недопустим." }
            extractDir.mkdirs()

            val plainZip = ZipFile(archive)
            val headers = plainZip.fileHeaders
            check(headers.size == 2 && headers.map { it.fileName }.toSet() == setOf(MANIFEST_ENTRY, BACKUP_ENTRY)) {
                "Архив должен содержать только один манифест и одну базу данных."
            }
            val encrypted = headers.any { it.isEncrypted }
            check(headers.all { it.isEncrypted == encrypted }) { "Формат архива некорректен." }
            val manifestHeader = headers.single { it.fileName == MANIFEST_ENTRY }
            val databaseHeader = headers.single { it.fileName == BACKUP_ENTRY }
            check(manifestHeader.uncompressedSize in 1..MAX_MANIFEST_BYTES &&
                databaseHeader.uncompressedSize in 1..MAX_DATABASE_ENTRY_BYTES) {
                "Размер распакованных данных недопустим."
            }
            val zip = if (encrypted) {
                require(password != null && password.isNotEmpty()) {
                    "Это старая зашифрованная копия. Введите пароль AES-256."
                }
                ZipFile(archive, password)
            } else {
                ZipFile(archive)
            }

            // Extract only the two expected entries; never unpack arbitrary archive paths.
            val manifestFile = File(extractDir, MANIFEST_ENTRY)
            zip.getInputStream(manifestHeader).use { input ->
                manifestFile.outputStream().use { output ->
                    copyBounded(input, output, MAX_MANIFEST_BYTES, "Размер манифеста превышает допустимый предел.")
                }
            }
            zip.getInputStream(databaseHeader).use { input ->
                tempDb.outputStream().use { output ->
                    copyBounded(input, output, MAX_DATABASE_ENTRY_BYTES, "Размер базы в архиве превышает допустимый предел.")
                }
            }
            val manifest = manifestFile.readText(Charsets.UTF_8)
            val validPlain = manifest.startsWith("MyCapital backup") &&
                manifest.contains("format=3") && manifest.contains("encryption=none") && !encrypted
            val validLegacy = manifest.startsWith("MyCapital backup") &&
                manifest.contains("format=2") && manifest.contains("encryption=AES-256") && encrypted
            check(validPlain || validLegacy) {
                "Файл не является резервной копией MyCapital поддерживаемого формата."
            }

            val version = validateDatabase(tempDb)
            check(manifest.contains("databaseVersion=$version")) { "Версия базы не совпадает с манифестом." }

            val target = context.getDatabasePath(DATABASE_FILE)
            val targetDirectory = requireNotNull(target.parentFile) { "Не удалось определить папку базы данных." }
            val rollback = File.createTempFile("mycapital-before-restore-", ".db", targetDirectory)
            val candidate = File.createTempFile("mycapital-restore-candidate-", ".db", targetDirectory)
            var restoreGateAcquired = false
            var databaseClosed = false
            var rollbackReady = false
            var candidateInstalled = false
            try {
                // Preflight Room migrations on a separate candidate before touching the live database.
                tempDb.copyTo(candidate, overwrite = true)
                val preparedVersion = migrateCandidateDatabase(context, candidate)
                check(preparedVersion == PORTFOLIO_DATABASE_VERSION) {
                    "Не удалось подготовить базу к текущей версии приложения."
                }

                // Initialize the singleton if restore is invoked before the first screen opens it.
                val currentDatabase = PortfolioDatabase.getInstance(context)
                check(PortfolioDatabase.beginRestore() === currentDatabase) {
                    "Экземпляр базы данных изменился перед началом восстановления."
                }
                restoreGateAcquired = true
                currentDatabase.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
                    check(cursor.moveToFirst() && cursor.getInt(0) == 0 &&
                        cursor.getInt(1) == cursor.getInt(2)) {
                        "Не удалось подготовить текущую базу к восстановлению."
                    }
                }
                PortfolioDatabase.closeForRestore()
                databaseClosed = true

                val wal = File(target.absolutePath + "-wal")
                check(!wal.exists() || wal.length() == 0L) {
                    "Журнал базы данных остался активным. Повторите восстановление."
                }
                removeDatabaseSidecars(target)
                if (target.exists()) {
                    target.copyTo(rollback, overwrite = true)
                    validateDatabase(rollback)
                    rollbackReady = true
                }

                java.nio.file.Files.move(
                    candidate.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
                candidateInstalled = true
            } catch (error: Exception) {
                if (databaseClosed && candidateInstalled) {
                    if (rollbackReady) {
                        val rollbackCandidate = File.createTempFile(
                            "mycapital-rollback-candidate-", ".db", targetDirectory
                        )
                        try {
                            rollback.copyTo(rollbackCandidate, overwrite = true)
                            validateDatabase(rollbackCandidate)
                            java.nio.file.Files.move(
                                rollbackCandidate.toPath(),
                                target.toPath(),
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING
                            )
                        } finally {
                            rollbackCandidate.delete()
                        }
                    } else {
                        check(target.delete() || !target.exists()) {
                            "Не удалось удалить неподтверждённую восстановленную базу."
                        }
                    }
                    removeDatabaseSidecars(target)
                }
                throw error
            } finally {
                if (restoreGateAcquired) PortfolioDatabase.endRestore()
                candidate.delete()
                rollback.delete()
            }
            return BackupInfo(version, tempDb.length())
        } finally {
            password?.fill('\u0000')
            archive.delete()
            extractDir.deleteRecursively()
        }
    }

    internal fun migrateCandidateDatabase(context: Context, candidate: File): Int {
        val database = Room.databaseBuilder(
            context.applicationContext,
            PortfolioDatabase::class.java,
            candidate.name
        ).addMigrations(
            PortfolioDatabase.MIGRATION_14_15,
            PortfolioDatabase.MIGRATION_15_16,
            PortfolioDatabase.MIGRATION_16_17,
            PortfolioDatabase.MIGRATION_17_18,
            PortfolioDatabase.MIGRATION_18_19,
            PortfolioDatabase.MIGRATION_19_20,
            PortfolioDatabase.MIGRATION_20_21
        ).build()
        try {
            database.openHelper.writableDatabase
        } finally {
            database.close()
        }
        removeDatabaseSidecars(candidate)
        return validateDatabase(candidate)
    }

    private fun removeDatabaseSidecars(databaseFile: File) {
        listOf(
            File(databaseFile.absolutePath + "-wal"),
            File(databaseFile.absolutePath + "-shm")
        ).forEach { sidecar ->
            check(!sidecar.exists() || sidecar.delete()) {
                "Не удалось удалить служебный файл базы данных: ${sidecar.name}."
            }
        }
    }

    private fun copyBounded(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        maxBytes: Long,
        errorMessage: String
    ): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(total <= maxBytes - count) { errorMessage }
            output.write(buffer, 0, count)
            total += count
        }
        return total
    }

    internal fun validateDatabase(file: File): Int {
        check(file.isFile && file.length() > 0L) { "В архиве отсутствует база данных." }
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val version = db.version
            check(version in MIN_SUPPORTED_DATABASE_VERSION..PORTFOLIO_DATABASE_VERSION) {
                "Версия базы в архиве ($version) не поддерживается. Допустимый диапазон: " +
                    "$MIN_SUPPORTED_DATABASE_VERSION–$PORTFOLIO_DATABASE_VERSION."
            }
            db.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                check(cursor.moveToFirst() && cursor.getString(0) == "ok") {
                    "Проверка целостности базы не пройдена."
                }
            }
            return version
        } finally {
            db.close()
        }
    }
}
