package com.dataturntable.connectors.lakehouse

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant
import java.util.UUID

/**
 * Records an EXPORT node handed to a batching connector (S3, ICEBERG, JDBC), waiting to be
 * written. The row is the durable acceptance of the delivery:
 *
 * - BUFFERED: accepted, not yet (or still being) written.
 * - DELIVERED: written; [payload] is cleared and only the key stays, so that a run executed
 *   again after a failover is not delivered twice.
 * - FAILED: the target cannot take these records (wrong type, unknown field); an operator
 *   corrects the target or the pipeline and retries them.
 */
@Entity
@Table(name = "connector_deliveries", uniqueConstraints = [UniqueConstraint(columnNames = ["connector_id", "delivery_key"])])
open class ConnectorDelivery {
    @Id
    var id: UUID? = null

    @Column(name = "connector_id", nullable = false)
    var connectorId: UUID? = null

    @Column(name = "delivery_key", nullable = false, length = 300)
    var deliveryKey: String? = null

    @Column(nullable = false, length = 20)
    var status: String = "BUFFERED"

    /** JSON array of records; null once delivered. */
    @Column(columnDefinition = "text")
    var payload: String? = null

    @Column(name = "records", nullable = false)
    var records: Int = 0

    @Column(name = "batch_id")
    var batchId: UUID? = null

    @Column(columnDefinition = "text")
    var error: String? = null

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.now()

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now()
}

/**
 * A group of deliveries written in one step. Its id identifies the write at the target
 * (object name, Iceberg snapshot property, batch column), which makes a repeated write of the
 * same batch recognisable. [openKey] holds the connector id while the batch is unfinished; it
 * is unique, so each connector has at most one open batch and its writes stay in order.
 */
@Entity
@Table(name = "connector_delivery_batches", uniqueConstraints = [UniqueConstraint(columnNames = ["open_key"])])
open class ConnectorDeliveryBatch {
    @Id
    var id: UUID? = null

    @Column(name = "connector_id", nullable = false)
    var connectorId: UUID? = null

    @Column(name = "open_key")
    var openKey: UUID? = null

    @Column(name = "records", nullable = false)
    var records: Int = 0

    @Column(nullable = false)
    var attempts: Int = 0

    @Column(name = "next_attempt_at", nullable = false)
    var nextAttemptAt: Instant = Instant.now()

    /** Set while a replica writes the batch; a claim that expired belongs to a replica that died. */
    @Column(name = "claimed_until")
    var claimedUntil: Instant? = null

    @Column(name = "last_error", columnDefinition = "text")
    var lastError: String? = null

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.now()

    @Column(name = "finished_at")
    var finishedAt: Instant? = null
}

/** Read position of a JDBC input: rows up to [position] are in the pipeline, up to [pending] being read. */
@Entity
@Table(name = "connector_cursors")
open class ConnectorCursor {
    @Id
    @Column(name = "connector_id")
    var connectorId: UUID? = null

    @Column(columnDefinition = "text")
    var position: String? = null

    @Column(columnDefinition = "text")
    var pending: String? = null

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now()
}
