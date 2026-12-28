package com.dataturntable.system

import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.lakehouse.S3Access
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Optional

class BackupStorageTest {
    private class Container(image: String) : GenericContainer<Container>(DockerImageName.parse(image))

    @TempDir lateinit var directory: Path

    private fun file(content: String): Path = Files.writeString(Files.createTempFile(directory, "f", ""), content)

    private fun check(storage: BackupStorage) {
        assertEquals(emptyList<String>(), storage.list())
        for (id in listOf("20260101T000000Z", "20260102T000000Z")) {
            storage.put(id, "platform.dump", file("dump of $id"))
            storage.put(id, BackupStorage.MANIFEST, file("{}"))
        }
        // Interrupted before the manifest was written.
        storage.put("20260103T000000Z", "platform.dump", file("half"))
        assertEquals(listOf("20260102T000000Z", "20260101T000000Z"), storage.list())
        val target = directory.resolve("read")
        storage.get("20260101T000000Z", "platform.dump", target)
        assertEquals("dump of 20260101T000000Z", Files.readString(target))
        storage.delete("20260101T000000Z")
        assertEquals(listOf("20260102T000000Z"), storage.list())
    }

    @Test
    fun `a directory keeps backups`() = check(DirectoryBackupStorage(directory.resolve("backups")))

    @Test
    @EnabledIf("com.dataturntable.test.DockerAvailability#available")
    fun `storage with the S3 interface keeps backups`() {
        Container("chrislusf/seaweedfs:4.59").withExposedPorts(8333).withEnv("AWS_ACCESS_KEY_ID", "key").withEnv("AWS_SECRET_ACCESS_KEY", "secret")
            .withCommand("server", "-s3", "-ip.bind=0.0.0.0").waitingFor(Wait.forHttp("/").forPort(8333).forStatusCode(403).withStartupTimeout(Duration.ofMinutes(2))).use { server ->
                server.start()
                val config = mapOf("endpoint" to "http://${server.host}:${server.getMappedPort(8333)}", "bucket" to "backups", "prefix" to "dt", "accessKeyId" to "key", "secretAccessKey" to "secret")
                val policy = DestinationPolicy(Optional.of(listOf("0.0.0.0/0", "::/0")))
                S3Access.client(config, policy).use { c -> c.createBucket { it.bucket("backups") } }
                check(S3BackupStorage(config, policy))
            }
    }
}
