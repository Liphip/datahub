package com.dataturntable.api

import com.dataturntable.audit.AuditService
import com.dataturntable.module.CodeModule
import com.dataturntable.module.ModuleVersion
import com.dataturntable.module.ModuleType
import com.dataturntable.tenant.Tenant
import com.dataturntable.auth.User
import com.dataturntable.security.SecurityUtils
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import jakarta.ws.rs.*
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

@Path("/api/internal/v1/modules")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
/**
 * Defines the class `ModuleResource`, the contract implemented by this source unit.
 */
class ModuleResource {

    @Inject
    lateinit var jwt: JsonWebToken

    @PersistenceContext
    lateinit var em: EntityManager

    @Inject
    lateinit var audit: AuditService

    /**
     * Modules are code that runs on the tenant's data, so every change is on record. The code itself
     * is not: the digest identifies it, and the version keeps it.
     */
    private fun audited(user: User, module: CodeModule, action: String, details: Map<String, Any?> = emptyMap()) =
        audit.record(user.id, module.tenant?.id, action, "module", module.id.toString(),
            mapOf("outcome" to "succeeded", "name" to module.name) + details)

    /**
     * Implements `currentUser` for this source unit.
     */
    private fun currentUser(): User? {
        val subject = jwt.subject ?: return null
        val userId = try { UUID.fromString(subject) } catch (_: Exception) { return null }
        return em.find(User::class.java, userId)
    }

    /**
     * Evaluates the named capability or state predicate.
     */
    private fun canonicalJson(value: Any?): String {
        return when (value) {
            null -> "null"
            is String -> value
            else -> try {
                com.dataturntable.json.JsonObjectMappers.create().writeValueAsString(value)
            } catch (_: Exception) {
                value.toString()
            }
        }
    }

    /**
     * Implements `contentFingerprint` for this source unit.
     */
    private fun contentFingerprint(
        code: String,
        requirements: String,
        config: Any?,
        versionTag: String?
    ): String {
        val normalized = listOf(
            code.trim(),
            requirements.trim(),
            canonicalJson(config),
            versionTag?.trim().orEmpty()
        ).joinToString("\n---\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun digest(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseModuleType(value: String): ModuleType? {
        return try {
            ModuleType.valueOf(value.uppercase())
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Implements `versionToMap` for this source unit.
     */
    private fun versionToMap(version: ModuleVersion): Map<String, Any?> {
        // Persistence uses JSON text; the API contract exposes the decoded object to editors.
        var config: Any? = version.config ?: emptyMap<String, Any?>()
        repeat(3) {
            if (config is String) {
                config = runCatching { com.dataturntable.json.JsonObjectMappers.create().readValue(config as String, Any::class.java) }
                    .getOrDefault(config)
            }
        }
        return mapOf(
            "id" to version.id,
            "moduleId" to version.module?.id,
            "version" to version.version,
            "versionTag" to version.versionTag,
            "contentFingerprint" to version.contentFingerprint,
            "artifactDigest" to version.artifactDigest,
            "dependencyDigest" to version.dependencyDigest,
            "runtimeImageDigest" to version.runtimeImageDigest,
            "code" to version.code,
            "requirements" to version.requirements,
            "config" to config,
            "isActive" to version.isActive,
            "createdAt" to version.createdAt
        )
    }

    /**
     * Implements `moduleToMap` for this source unit.
     */
    private fun moduleToMap(module: CodeModule, includeVersions: Boolean = false): Map<String, Any?> {
        val base = mutableMapOf<String, Any?>(
            "id" to module.id,
            "tenantId" to module.tenant?.id,
            "name" to module.name,
            "description" to module.description,
            "moduleType" to module.moduleType?.name,
            "isActive" to module.isActive,
            "createdAt" to module.createdAt
        )
        val versions = em.createQuery(
            "SELECT v FROM ModuleVersion v WHERE v.module.id = :moduleId ORDER BY v.version DESC",
            ModuleVersion::class.java
        )
            .setParameter("moduleId", module.id)
            .resultList
        base["versionCount"] = versions.size
        base["latestVersionId"] = versions.firstOrNull()?.id
        base["defaultVersionId"] = module.defaultVersion?.id ?: versions.firstOrNull { it.isActive }?.id ?: versions.firstOrNull()?.id
        if (includeVersions) {
            base["versions"] = versions.map { versionToMap(it) }
        }
        return base
    }
    
    @GET
    /**
     * Retrieves or enumerates the requested state.
     */
    fun list(@QueryParam("tenantId") tenantId: String, @QueryParam("type") type: String?): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantUuid = try {
            UUID.fromString(tenantId)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()
        }
        if (!SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "module:read")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        val parsedType = type?.let { parseModuleType(it) }
        if (type != null && parsedType == null) {
            return Response.status(400).entity(mapOf("error" to "Invalid module type")).build()
        }

        val modules = if (parsedType != null) {
            em.createQuery(
                "SELECT m FROM CodeModule m WHERE m.tenant.id = :tenantId AND m.moduleType = :moduleType",
                CodeModule::class.java
            )
                .setParameter("tenantId", tenantUuid)
                .setParameter("moduleType", parsedType)
                .resultList
        } else {
            em.createQuery(
                "SELECT m FROM CodeModule m WHERE m.tenant.id = :tenantId",
                CodeModule::class.java
            )
                .setParameter("tenantId", tenantUuid)
                .resultList
        }

        return Response.ok(modules.map { moduleToMap(it, includeVersions = false) }).build()
    }
    
    @POST
    @Transactional
    /**
     * Creates or persists the requested state.
     */
    fun create(@QueryParam("tenantId") tenantIdQuery: String?, request: Map<String, Any>): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantId = tenantIdQuery ?: (request["tenantId"] as? String)
        val name = request["name"] as? String ?: return Response.status(400).entity(mapOf("error" to "Name is required")).build()
        val moduleType = request["moduleType"] as? String ?: return Response.status(400).entity(mapOf("error" to "Module type is required")).build()
        val parsedModuleType = parseModuleType(moduleType)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid module type")).build()
        
        if (tenantId == null) {
            return Response.status(400).entity(mapOf("error" to "Tenant ID is required")).build()
        }

        val tenantUuid = try {
            UUID.fromString(tenantId)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()
        }
        
        val tenant = em.find(Tenant::class.java, tenantUuid)
            ?: return Response.status(400).entity(mapOf("error" to "Tenant not found")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "module:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        
        val module = CodeModule().apply {
            this.name = name
            this.tenant = tenant
            this.description = request["description"] as? String
            this.moduleType = parsedModuleType
            this.isActive = true
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        module.persist()
        audited(currentUser, module, "module.created", mapOf("moduleType" to parsedModuleType.name))

        return Response.status(201).entity(mapOf("id" to module.id, "name" to module.name)).build()
    }
    
    @GET
    @Path("/{id}")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun get(@PathParam("id") id: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
        return if (module != null) {
            val moduleTenantId = module.tenant?.id?.toString()
                ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
            if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:read")) {
                return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
            }
            Response.ok(moduleToMap(module, includeVersions = true)).build()
        } else {
            Response.status(404).entity(mapOf("error" to "Module not found")).build()
        }
    }

    @PATCH
    @Path("/{id}")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun update(@PathParam("id") id: String, request: Map<String, Any>): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
            ?: return Response.status(404).entity(mapOf("error" to "Module not found")).build()
        val moduleTenantId = module.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        request["name"]?.let { module.name = it as String }
        request["description"]?.let { module.description = it as String }
        request["isActive"]?.let { module.isActive = it as Boolean }
        module.updatedAt = java.time.Instant.now()
        module.persist()
        audited(currentUser, module, "module.updated", mapOf("changed" to request.keys.sorted(), "isActive" to module.isActive))
        return Response.ok(moduleToMap(module, includeVersions = true)).build()
    }
    
    @DELETE
    @Path("/{id}")
    @Transactional
    /**
     * Removes, stops, or releases the requested state.
     */
    fun delete(@PathParam("id") id: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
        return if (module != null) {
            val moduleTenantId = module.tenant?.id?.toString()
                ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
            if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:delete")) {
                return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
            }
            audited(currentUser, module, "module.deleted")
            module.delete()
            Response.noContent().build()
        } else {
            Response.status(404).entity(mapOf("error" to "Module not found")).build()
        }
    }
    
    @GET
    @Path("/{id}/versions")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getVersions(@PathParam("id") id: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
            ?: return Response.status(404).entity(mapOf("error" to "Module not found")).build()
        val moduleTenantId = module.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:read")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        val versions = em.createQuery(
            "SELECT v FROM ModuleVersion v WHERE v.module.id = :moduleId ORDER BY v.version DESC",
            ModuleVersion::class.java
        )
            .setParameter("moduleId", moduleId)
            .resultList
        return Response.ok(versions.map { versionToMap(it) }).build()
    }
    
    @POST
    @Path("/{id}/versions")
    @Transactional
    /**
     * Creates or persists the requested state.
     */
    fun createVersion(@PathParam("id") id: String, request: Map<String, Any>): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
            ?: return Response.status(404).entity(mapOf("error" to "Module not found")).build()
        val moduleTenantId = module.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        
        val code = request["code"] as? String ?: return Response.status(400).entity(mapOf("error" to "Code is required")).build()
        val requirements = request["requirements"] as? String ?: ""
        val versionTag = request["versionTag"] as? String
        val config = request["config"] ?: emptyMap<String, Any?>()
        if (config !is Map<*, *>) {
            return Response.status(400).entity(mapOf("error" to "Module config must be a JSON object")).build()
        }
        val fingerprint = contentFingerprint(code, requirements, config, versionTag)

        val existingVersions = em.createQuery(
            "SELECT v FROM ModuleVersion v WHERE v.module.id = :moduleId ORDER BY v.version DESC",
            ModuleVersion::class.java
        )
            .setParameter("moduleId", moduleId)
            .resultList

        val latestVersion = existingVersions.firstOrNull()
        if (latestVersion != null && latestVersion.contentFingerprint == fingerprint) {
            module.updatedAt = java.time.Instant.now()
            module.persist()
            return Response.ok(versionToMap(latestVersion) + mapOf("createdNewVersion" to false)).build()
        }

        val latestVersionNumber = em.createQuery(
            "SELECT COALESCE(MAX(v.version), 0) FROM ModuleVersion v WHERE v.module.id = :moduleId",
            java.lang.Integer::class.java
        )
            .setParameter("moduleId", moduleId)
            .singleResult
            .toInt()

        val version = ModuleVersion().apply {
            this.module = module
            this.version = latestVersionNumber + 1
            this.versionTag = versionTag
            this.contentFingerprint = fingerprint
            this.artifactDigest = digest(code)
            this.dependencyDigest = digest(requirements)
            this.runtimeImageDigest = request["runtimeImageDigest"] as? String
            this.code = code
            this.requirements = requirements
            this.config = canonicalJson(config)
            this.isActive = true
            this.createdAt = java.time.Instant.now()
        }
        version.persist()

        if (module.defaultVersion == null) {
            module.defaultVersion = version
        }
        module.updatedAt = java.time.Instant.now()
        module.persist()
        audited(currentUser, module, "module.version.created", mapOf("version" to version.version, "codeDigest" to version.artifactDigest, "requirementsDigest" to version.dependencyDigest))

        return Response.status(201).entity(versionToMap(version) + mapOf("createdNewVersion" to true)).build()
    }

    @PATCH
    @Path("/{id}/versions/{versionId}")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun updateVersion(@PathParam("id") id: String, @PathParam("versionId") versionId: String, request: Map<String, Any>): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val versionUuid = try {
            UUID.fromString(versionId)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid version id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
            ?: return Response.status(404).entity(mapOf("error" to "Module not found")).build()
        val moduleTenantId = module.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        val version = em.find(ModuleVersion::class.java, versionUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Version not found")).build()
        if (version.module?.id != module.id) {
            return Response.status(400).entity(mapOf("error" to "Version does not belong to module")).build()
        }

        request["isActive"]?.let { version.isActive = it as Boolean }
        request["versionTag"]?.let { version.versionTag = it as String }
        version.persist()

        if (module.defaultVersion?.id == version.id && !version.isActive) {
            val replacementDefault = em.createQuery(
                "SELECT v FROM ModuleVersion v WHERE v.module.id = :moduleId AND v.isActive = true ORDER BY v.version DESC",
                ModuleVersion::class.java
            )
                .setParameter("moduleId", module.id)
                .setMaxResults(1)
                .resultList
                .firstOrNull()
            module.defaultVersion = replacementDefault
            module.updatedAt = java.time.Instant.now()
            module.persist()
        }

        audited(currentUser, module, "module.version.updated", mapOf("version" to version.version, "isActive" to version.isActive, "versionTag" to version.versionTag, "defaultVersion" to module.defaultVersion?.version))
        return Response.ok(versionToMap(version) + mapOf("defaultVersionId" to module.defaultVersion?.id)).build()
    }

    @POST
    @Path("/{id}/versions/{versionId}/default")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun setDefaultVersion(@PathParam("id") id: String, @PathParam("versionId") versionId: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val moduleId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid module id")).build()
        }
        val versionUuid = try {
            UUID.fromString(versionId)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid version id")).build()
        }
        val module = em.find(CodeModule::class.java, moduleId)
            ?: return Response.status(404).entity(mapOf("error" to "Module not found")).build()
        val moduleTenantId = module.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Module tenant not found")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, moduleTenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, moduleTenantId, "module:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        val version = em.find(ModuleVersion::class.java, versionUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Version not found")).build()
        if (version.module?.id != module.id) {
            return Response.status(400).entity(mapOf("error" to "Version does not belong to module")).build()
        }
        if (!version.isActive) {
            return Response.status(400).entity(mapOf("error" to "Default version must be active")).build()
        }

        val previous = module.defaultVersion?.version
        module.defaultVersion = version
        module.updatedAt = java.time.Instant.now()
        module.persist()
        audited(currentUser, module, "module.version.default_changed", mapOf("version" to version.version, "previousVersion" to previous))
        return Response.ok(moduleToMap(module, includeVersions = true)).build()
    }
}
