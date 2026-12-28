package com.dataturntable.security

import com.dataturntable.auth.User
import com.dataturntable.dto.UserDto
import java.util.UUID

/**
 * Defines the object `SecurityUtils`, the contract implemented by this source unit.
 */
object SecurityUtils {
    
    /**
     * Converts a value into the representation required by its caller.
     */
    fun toUserDto(user: User): UserDto {
         val primaryTenant = user.getPrimaryTenant()
          return UserDto(
              id = user.id.toString(),
              email = user.email ?: "",
              firstName = user.firstName,
              lastName = user.lastName,
              tenantId = primaryTenant?.id?.toString(),
              roleName = primaryTenant?.id?.let { user.getMembershipForTenant(it)?.role?.name },
              abilities = user.getAllAbilities(primaryTenant?.id).toList(),
              superadmin = user.isSuperAdmin()
          )
    }
    
    /** Whether [user] holds [ability] in the tenant [tenantId]; an invalid id is refused. */
    fun hasAbility(user: User?, tenantId: String?, ability: String): Boolean {
        if (user == null) return false
        if (user.isSuperAdmin()) return true
        val tenant = runCatching { UUID.fromString(tenantId) }.getOrNull() ?: return false
        return user.hasAbility(ability, tenant)
    }

    /** IAM-08: the abilities among [requested] that [user] does not hold in [tenantId] and so may not grant. */
    fun notGrantable(user: User, tenantId: UUID?, requested: Collection<String>): List<String> {
        if (user.isSuperAdmin()) return emptyList()
        if (tenantId == null) return requested.toList()
        val held = user.getAllAbilities(tenantId)
        return if ("*" in held) emptyList() else requested.filter { it !in held }
    }
    
    /**
     * Evaluates the named capability or state predicate.
     */
    fun canAccessTenant(user: User?, tenantId: String): Boolean {
        if (user == null) return false
        if (user.isSuperAdmin()) return true
        val tenantUuid = try {
            UUID.fromString(tenantId)
        } catch (_: Exception) {
            return false
        }
        return user.canAccessTenant(tenantUuid)
    }
}
