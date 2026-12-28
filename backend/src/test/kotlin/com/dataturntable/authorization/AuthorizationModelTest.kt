package com.dataturntable.authorization

import com.dataturntable.auth.User
import com.dataturntable.tenant.Membership
import com.dataturntable.tenant.Role
import com.dataturntable.tenant.Tenant
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AuthorizationModelTest {
    @Test
    fun `root tenant administrator is not implicitly a platform administrator`() {
        val rootTenant = Tenant().apply { id = UUID.randomUUID() }
        val tenantAdmin = Role().apply {
            name = "Tenant Admin"
            abilities = "[\"manage:tenant\"]"
        }
        val user = User().apply {
            memberships += Membership().apply {
                tenant = rootTenant
                role = tenantAdmin
            }
        }

        assertFalse(user.isSuperAdmin())
        assertTrue(user.hasAbility("manage:tenant", rootTenant.id!!))
    }

    @Test
    fun `relational grants participate in effective authorization`() {
        val ability = Ability().apply { value = "module:read" }
        val user = User().apply { grantedAbilities += ability }

        assertTrue(user.hasAbility("module:read", UUID.randomUUID()))
        assertFalse(user.hasAbility("read", UUID.randomUUID()))
    }

    @Test
    fun `an administrator of one tenant is only a viewer in another`() {
        fun member(role: String, abilities: String) = Membership().apply {
            tenant = Tenant().apply { id = UUID.randomUUID() }
            this.role = Role().apply { name = role; this.abilities = abilities }
        }
        val admin = member("Tenant Admin", "[\"pipeline:read\",\"pipeline:write\"]")
        val viewer = member("Viewer", "[\"pipeline:read\"]")
        val user = User().apply { memberships += listOf(admin, viewer) }

        assertTrue(user.hasAbility("pipeline:write", admin.tenant!!.id!!))
        assertTrue(user.hasAbility("pipeline:read", viewer.tenant!!.id!!))
        assertFalse(user.hasAbility("pipeline:write", viewer.tenant!!.id!!))
        assertFalse("pipeline:write" in user.getAllAbilities(viewer.tenant!!.id))
    }
}
