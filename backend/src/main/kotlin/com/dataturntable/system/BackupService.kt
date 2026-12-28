package com.dataturntable.system

import com.dataturntable.audit.AuditService
import com.dataturntable.auth.User
import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.grafana.GrafanaSyncJob
import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.json.JsonObjectMappers
import com.dataturntable.system.PostgresDatabase.Companion.first
import com.fasterxml.jackson.databind.JsonNode
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import org.eclipse.microprofile.config.Config
import org.flywaydb.core.Flyway
import org.jboss.logging.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.Optional
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Backups of the databases that hold durable data (OPS-03): the platform database, the pipeline
 * data and, where configured, the dashboards. A backup is complete when its manifest is written, and the manifest is what the
 * list is made from, so a new installation sees the backups of the lost one.
 */
@ApplicationScoped
class BackupService(
    private val config: Config,
    private val em: EntityManager,
    private val state: SystemStateStore,
    private val audit: AuditService,
    private val role: RuntimeRoleConfig,
    private val flyway: Flyway,
) {
    class BackupRefusedException(message: String) : IllegalStateException(message)

    data class Schedule(val enabled: Boolean, val time: String, val zone: String, val keep: Int)

    /** [status]: IDLE, RUNNING, SUCCEEDED or FAILED, of the latest [action] (backup or restore). */
    data class Activity(val status: String, val action: String?, val backup: String?, val startedAt: String?, val finishedAt: String?, val error: String?)

    private val log = Logger.getLogger(BackupService::class.java)
    private val json = JsonObjectMappers.create()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "backup").apply { isDaemon = true } }
    private val heartbeat = Executors.newSingleThreadScheduledExecutor { Thread(it, "backup-heartbeat").apply { isDaemon = true } }

    private fun setting(name: String): String? = config.getOptionalValue("dataturntable.backup.$name", String::class.java).orElse(null)?.trim()?.ifEmpty { null }

    val storage: BackupStorage? by lazy {
        val directory = setting("directory"); val bucket = setting("s3.bucket")
        when {
            directory != null -> DirectoryBackupStorage(Path.of(directory))
            bucket != null -> S3BackupStorage(mapOf("bucket" to bucket, "endpoint" to setting("s3.endpoint"), "region" to setting("s3.region"), "prefix" to setting("s3.prefix"),
                "accessKeyId" to setting("s3.access-key-id"), "secretAccessKey" to setting("s3.secret-access-key")), OPERATOR)
            else -> null
        }
    }

    private fun databases(): List<PostgresDatabase> {
        fun value(key: String) = config.getOptionalValue(key, String::class.java).orElse("")
        val tools = setting("tools-directory")?.let(Path::of)
        // Dashboards that users built. Optional: backups without it stay restorable, and the current ones remain.
        val dashboards = setting("dashboards.jdbc-url")?.let { PostgresDatabase("dashboards", it, setting("dashboards.username").orEmpty(), setting("dashboards.password").orEmpty(), tools) }
        return listOfNotNull(
            PostgresDatabase("platform", value("quarkus.datasource.jdbc.url"), value("quarkus.datasource.username"), value("quarkus.datasource.password"), tools),
            PostgresDatabase("pipeline-data", value("dataturntable.pipeline-data.jdbc.url"), value("dataturntable.pipeline-data.jdbc.username"), value("dataturntable.pipeline-data.jdbc.password"), tools),
            dashboards,
        )
    }

    // ── Schedule and state ───────────────────────────────────────────────────

    fun schedule(): Schedule = state.read(SCHEDULE).let {
        Schedule(it["enabled"] == true, it["time"]?.toString() ?: "02:00", it["zone"]?.toString() ?: "UTC", (it["keep"] as? Number)?.toInt() ?: 14)
    }

    fun saveSchedule(schedule: Schedule) {
        require(runCatching { LocalTime.parse(schedule.time) }.isSuccess) { "time must be HH:MM" }
        require(runCatching { ZoneId.of(schedule.zone) }.isSuccess) { "zone must be a time zone such as Europe/Berlin" }
        require(schedule.keep in 1..1000) { "keep must be between 1 and 1000" }
        if (schedule.enabled) requireStorage()
        // Starts with the next due time, not with one that has passed today.
        state.update(SCHEDULE) { mapOf("enabled" to schedule.enabled, "time" to schedule.time, "zone" to schedule.zone, "keep" to schedule.keep, "since" to Instant.now().toString()) }
    }

    fun activity(): Activity = state.read(ACTIVITY).let {
        val lost = it["status"] == RUNNING && isStale(it)
        Activity(if (lost) FAILED else it["status"]?.toString() ?: "IDLE", it["action"]?.toString(), it["backup"]?.toString(), it["startedAt"]?.toString(), it["finishedAt"]?.toString(),
            if (lost) "Interrupted: the control API stopped meanwhile" else it["error"]?.toString())
    }

    /** Problems an administrator should hear about: null when the last scheduled backup worked. */
    fun problem(now: Instant = Instant.now()): String? {
        val schedule = schedule()
        if (!schedule.enabled || !role.isControlApi()) return null
        val activity = activity()
        if (activity.action == "backup" && activity.status == FAILED) return "The backup of ${activity.startedAt} failed: ${activity.error}"
        val due = lastDue(schedule, now)
        val done = state.read(SCHEDULE)["lastRun"]?.toString()?.let(Instant::parse) ?: state.read(SCHEDULE)["since"]?.toString()?.let(Instant::parse) ?: return null
        return if (done.isBefore(due) && due.isBefore(now.minus(Duration.ofHours(1)))) "The backup due at $due did not start" else null
    }

    private fun lastDue(schedule: Schedule, now: Instant): Instant {
        val local = now.atZone(ZoneId.of(schedule.zone))
        val today = local.with(LocalTime.parse(schedule.time))
        return (if (today.isAfter(local)) today.minusDays(1) else today).toInstant()
    }

    @Scheduled(every = "60s", delayed = "20s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun startDueBackup() {
        if (!role.backgroundEnabled() || !role.isControlApi() || storage == null) return
        startIfDue(Instant.now())
    }

    internal fun startIfDue(now: Instant): Boolean {
        val schedule = schedule()
        if (!schedule.enabled) return false
        val due = lastDue(schedule, now)
        // Whichever replica writes this first runs the backup.
        val mine = state.update(SCHEDULE) { current ->
            val since = (current["lastRun"] ?: current["since"])?.toString()?.let(Instant::parse)
            if (since != null && !since.isBefore(due)) null else current + ("lastRun" to now.toString())
        }
        if (mine) runCatching { startBackup(null, scheduled = true) }.onFailure { log.warnf("Scheduled backup not started: %s", it.message) }
        return mine
    }

    // ── Backup ───────────────────────────────────────────────────────────────

    private fun requireStorage() = storage ?: throw BackupRefusedException("No backup destination is configured")

    fun startBackup(actor: UUID?, scheduled: Boolean = false): String {
        val storage = requireStorage()
        val id = STAMP.format(Instant.now())
        start("backup", id, actor) {
            try {
                backup(storage, id, scheduled)
            } catch (e: Exception) {
                runCatching { storage.delete(id) }
                throw e
            }
            if (scheduled) removeOld(storage, schedule().keep)
        }
        return id
    }

    internal fun backup(storage: BackupStorage, id: String, scheduled: Boolean) = inWorkDirectory { work ->
        val started = Instant.now()
        val files = databases().map { database ->
            val file = work.resolve("${database.label}.dump")
            database.dump(file)
            storage.put(id, file.fileName.toString(), file)
            mapOf("name" to file.fileName.toString(), "database" to database.label, "size" to Files.size(file), "sha256" to sha256(file), "roles" to database.roles()).also { Files.delete(file) }
        }
        val manifest = work.resolve(BackupStorage.MANIFEST)
        Files.write(manifest, json.writeValueAsBytes(mapOf("id" to id, "createdAt" to started.toString(), "seconds" to Duration.between(started, Instant.now()).seconds,
            "version" to version(), "schemaVersion" to databaseSchema(), "scheduled" to scheduled, "files" to files)))
        storage.put(id, BackupStorage.MANIFEST, manifest)
    }

    private fun removeOld(storage: BackupStorage, keep: Int) = storage.list().map { manifest(storage, it) }.filter { it.path("scheduled").asBoolean() }.drop(keep)
        .forEach { storage.delete(it.path("id").asText()); log.infof("Backup %s removed, %d are kept", it.path("id").asText(), keep) }

    fun list(): List<Map<String, Any?>> {
        val storage = storage ?: return emptyList()
        val schema = releaseSchema
        return storage.list().take(LISTED).map { id ->
            val manifest = manifest(storage, id)
            mapOf("id" to id, "createdAt" to manifest.path("createdAt").asText(), "seconds" to manifest.path("seconds").asLong(), "version" to manifest.path("version").asText(),
                "scheduled" to manifest.path("scheduled").asBoolean(), "size" to manifest.path("files").sumOf { it.path("size").asLong() }, "restorable" to (manifest.path("schemaVersion").asText() == schema))
        }
    }

    fun delete(id: String) {
        val storage = requireStorage()
        if (id !in storage.list()) throw NoSuchElementException("Backup not found")
        storage.delete(id)
    }

    private fun manifest(storage: BackupStorage, id: String): JsonNode = inWorkDirectory { work ->
        work.resolve(BackupStorage.MANIFEST).let { storage.get(id, BackupStorage.MANIFEST, it); json.readTree(it.toFile()) }
    }

    // ── Restore ──────────────────────────────────────────────────────────────

    /**
     * Replaces the databases by those of a backup. They are loaded next to the ones in use and
     * change places only when all are complete; the replaced ones stay as `<name>_before_<time>`.
     */
    fun startRestore(id: String, actor: UUID?) {
        val storage = requireStorage()
        if (!BackupStorage.ID.matches(id) || id !in storage.list()) throw NoSuchElementException("Backup not found")
        val manifest = manifest(storage, id)
        if (manifest.path("schemaVersion").asText() != releaseSchema) {
            throw BackupRefusedException("The backup was made by version ${manifest.path("version").asText()} with another database structure; restore it with that version and upgrade afterwards")
        }
        start("restore", id, actor) { restore(storage, id, manifest) }
    }

    internal fun restore(storage: BackupStorage, id: String, manifest: JsonNode) = inWorkDirectory { work ->
        val stamp = STAMP.format(Instant.now()).lowercase()
        fun entry(database: PostgresDatabase) = manifest.path("files").firstOrNull { it.path("database").asText() == database.label }
        val databases = databases().filter { it.label != "dashboards" || entry(it) != null }
        try {
            for (database in databases) {
                val entry = entry(database) ?: throw IllegalStateException("The backup does not contain ${database.label}")
                val file = work.resolve("${database.label}.dump")
                storage.get(id, "${database.label}.dump", file)
                check(sha256(file) == entry.path("sha256").asText()) { "The backup is damaged: the checksum of ${database.label} is wrong" }
                database.createMissingRoles(entry.path("roles").map { it.asText() })
                database.restoreInto("${database.name}_restore_$stamp", file)
                Files.delete(file)
            }
        } catch (e: Exception) {
            databases.forEach { runCatching { it.drop("${it.name}_restore_$stamp") } }
            throw e
        }
        val swapped = mutableListOf<PostgresDatabase>()
        try {
            for (database in databases) { database.swapIn("${database.name}_restore_$stamp", "${database.name}_before_$stamp"); swapped += database }
        } catch (e: Exception) {
            swapped.forEach { it.swapBack("${it.name}_before_$stamp") }
            throw e
        }
        log.infof("Backup %s restored. The replaced databases are kept as *_before_%s", id, stamp)
    }

    // ── Execution ────────────────────────────────────────────────────────────

    /** Runs [work] in the background, one at a time in the whole installation. */
    private fun start(action: String, backup: String, actor: UUID?, work: () -> Unit) {
        val begun = mapOf("status" to RUNNING, "action" to action, "backup" to backup, "startedAt" to Instant.now().toString())
        val free = state.update(ACTIVITY) { current -> if (current["status"] == RUNNING && !isStale(current)) null else begun + ("seenAt" to Instant.now().toString()) }
        if (!free) throw BackupRefusedException("A backup or restore is already running")
        record(actor, "system.$action.started", backup, "started")
        worker.execute {
            val beat = heartbeat.scheduleAtFixedRate({ runCatching { state.update(ACTIVITY) { if (it["status"] == RUNNING) it + ("seenAt" to Instant.now().toString()) else null } } }, 30, 30, TimeUnit.SECONDS)
            val error = try {
                work()
                null
            } catch (e: Exception) {
                log.errorf(e, "%s %s failed", action, backup)
                (e.message ?: e.javaClass.simpleName).take(1000)
            } finally {
                beat.cancel(true)
            }
            val result = begun + mapOf("status" to if (error == null) SUCCEEDED else FAILED, "finishedAt" to Instant.now().toString(), "error" to error)
            // After a restore the first connections of the pool still belong to the replaced database.
            retrying { state.update(ACTIVITY) { result } }
            // The Grafana instances may lack what the restored platform believes to have set up there.
            if (action == "restore" && error == null) retrying { state.update(GrafanaSyncJob.KEY) { it - "layout" } }
            retrying { record(actor, "system.$action.finished", backup, if (error == null) "succeeded" else "failed", error) }
        }
    }

    private fun isStale(activity: Map<String, Any?>) = activity["seenAt"]?.toString()?.let(Instant::parse)?.isBefore(Instant.now().minusSeconds(120)) ?: true

    private fun record(actor: UUID?, action: String, backup: String, outcome: String, error: String? = null) = QuarkusTransaction.requiringNew().run {
        // The person who started it need not exist in a restored database.
        val known = actor?.takeIf { em.find(User::class.java, it) != null }
        audit.record(known, null, action, "backup", backup, mapOf("outcome" to outcome) + (if (error != null) mapOf("error" to error) else emptyMap()) +
            (if (known == null && actor != null) mapOf("startedBy" to actor.toString()) else emptyMap()))
    }

    private fun retrying(block: () -> Unit) {
        for (attempt in 1..60) {
            try { return block() } catch (e: Exception) { if (attempt == 60) log.errorf(e, "State of the backup could not be stored") else Thread.sleep(500) }
        }
    }

    /** The database structure this release works with. After going back from a failed upgrade it is older than the database. */
    private val releaseSchema: String by lazy { flyway.info().all().filter { it.version != null && it.state.isResolved }.maxOfOrNull { it.version }?.version ?: "0" }

    private fun version() = config.getOptionalValue("quarkus.application.version", String::class.java).orElse("unknown")

    /** Of the database now, which a newer release may already have changed. */
    private fun databaseSchema(): String = databases().first().connect { it.first("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1") } ?: "0"

    private fun <T> inWorkDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("dt-backup")
        try { return block(directory) } finally { directory.toFile().deleteRecursively() }
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }

    @PreDestroy
    fun stop() {
        worker.shutdownNow(); heartbeat.shutdownNow()
    }

    private companion object {
        /** The address comes from the operator, who may name a server in the own network; tenants cannot. */
        val OPERATOR = DestinationPolicy(Optional.of(listOf("0.0.0.0/0", "::/0")))
        const val SCHEDULE = "backup.schedule"
        const val ACTIVITY = "backup.activity"
        const val RUNNING = "RUNNING"
        const val SUCCEEDED = "SUCCEEDED"
        const val FAILED = "FAILED"
        const val LISTED = 100
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    }
}
