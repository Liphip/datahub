package com.dataturntable.auth

import com.dataturntable.PanacheBase
import com.dataturntable.tenant.Tenant
import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.Instant
import java.util.UUID

/** A non-interactive credential, see [Kind]. */
@Entity
@Table(name = "api_keys", uniqueConstraints = [UniqueConstraint(columnNames = ["tenant_id", "name"])])
class ApiKey : PanacheBase() {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "tenant_id", nullable = false)
    var tenant: Tenant? = null

    enum class Kind {
        /** Pushes data into the pipelines and connectors listed in [abilities], nothing else. */
        INGEST,
        /** Uses the management and data APIs as [serviceAccount]. */
        MANAGEMENT,
    }

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var kind: Kind = Kind.INGEST

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    var serviceAccount: User? = null

    @Column(nullable = false)
    var name: String? = null

    @Column(name = "key_hash", nullable = false)
    var keyHash: String? = null

    /** JSON array: exact grants of an ingest key (ingest:pipeline:<uuid>) or the scopes of a management key. */
    @Column(nullable = false, columnDefinition = "text")
    var abilities: String = "[]"

    @Column(name = "expires_at")
    var expiresAt: Instant? = null

    @Column(name = "last_used_at")
    var lastUsedAt: Instant? = null

    @Column(name = "is_active", nullable = false)
    var isActive: Boolean = true
}
