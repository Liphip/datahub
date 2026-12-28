package com.dataturntable.system

import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.lakehouse.S3Access
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Where backups lie: one folder per backup, complete once its [MANIFEST] exists. */
interface BackupStorage {
    val description: String

    /** Identifiers of the complete backups, newest first. */
    fun list(): List<String>
    fun put(backup: String, name: String, file: Path)
    fun get(backup: String, name: String, target: Path)
    fun delete(backup: String)

    companion object {
        const val MANIFEST = "manifest.json"
        val ID = Regex("\\d{8}T\\d{6}Z")
    }
}

class DirectoryBackupStorage(private val root: Path) : BackupStorage {
    override val description = root.toString()

    override fun list(): List<String> = if (!Files.isDirectory(root)) emptyList() else Files.list(root).use { entries ->
        entries.filter { Files.exists(it.resolve(BackupStorage.MANIFEST)) }.map { it.fileName.toString() }.toList()
    }.filter(BackupStorage.ID::matches).sortedDescending()

    override fun put(backup: String, name: String, file: Path) {
        val folder = Files.createDirectories(root.resolve(backup))
        val part = folder.resolve("$name.part")
        Files.copy(file, part, StandardCopyOption.REPLACE_EXISTING)
        Files.move(part, folder.resolve(name), StandardCopyOption.ATOMIC_MOVE)
    }

    override fun get(backup: String, name: String, target: Path) {
        Files.copy(root.resolve(backup).resolve(name), target, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(backup: String) {
        val folder = root.resolve(backup)
        // First what makes it count as complete.
        Files.deleteIfExists(folder.resolve(BackupStorage.MANIFEST))
        if (Files.isDirectory(folder)) Files.list(folder).use { files -> files.forEach(Files::delete) }
        Files.deleteIfExists(folder)
    }
}

/** Any storage with the S3 interface. One object holds at most 5 GiB. */
class S3BackupStorage(private val config: Map<String, Any?>, private val policy: DestinationPolicy) : BackupStorage {
    private val bucket = config["bucket"].toString()
    private val prefix = S3Access.prefix(config)
    override val description = "s3://$bucket/$prefix"

    private fun <T> client(use: (S3Client) -> T): T = S3Access.client(config, policy).use(use)

    override fun list(): List<String> = client { s3 ->
        s3.listObjectsV2Paginator { it.bucket(bucket).prefix(prefix) }.contents().map { it.key().removePrefix(prefix) }
            .filter { it.endsWith("/${BackupStorage.MANIFEST}") }.map { it.substringBefore('/') }.filter(BackupStorage.ID::matches).sortedDescending()
    }

    override fun put(backup: String, name: String, file: Path) {
        require(Files.size(file) <= MAX_OBJECT) { "$name is larger than 5 GiB, more than one S3 upload can hold; use a directory as destination" }
        client { s3 -> s3.putObject({ it.bucket(bucket).key("$prefix$backup/$name") }, RequestBody.fromFile(file)) }
    }

    override fun get(backup: String, name: String, target: Path) {
        Files.deleteIfExists(target)
        client { s3 -> s3.getObject({ it.bucket(bucket).key("$prefix$backup/$name") }, target) }
    }

    override fun delete(backup: String) = client { s3 ->
        val keys = s3.listObjectsV2Paginator { it.bucket(bucket).prefix("$prefix$backup/") }.contents().map { it.key() }
        keys.sortedByDescending { it.endsWith("/${BackupStorage.MANIFEST}") }.forEach { key -> s3.deleteObject { it.bucket(bucket).key(key) } }
    }

    private companion object {
        const val MAX_OBJECT = 5L * 1024 * 1024 * 1024
    }
}
