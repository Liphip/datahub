package com.dataturntable.security

import com.dataturntable.auth.User
import com.dataturntable.tenant.Membership
import com.dataturntable.tenant.Role
import com.dataturntable.tenant.Tenant
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AbilityEvaluatorTest {
    @Test
    fun `grants only an exact token or wildcard token`() {
        val serialized = "[\"module:read\", \"report:read\"]"

        assertTrue(AbilityEvaluator.hasAbility(serialized, "module:read"))
        assertFalse(AbilityEvaluator.hasAbility(serialized, "read"))
        assertFalse(AbilityEvaluator.hasAbility(serialized, "module"))
        assertFalse(AbilityEvaluator.hasAbility(serialized, "module:rea"))
        assertFalse(AbilityEvaluator.hasAbility(serialized, "module:read:all"))
    }

    @Test
    fun `does not interpret malformed serialized abilities as permissions`() {
        assertFalse(AbilityEvaluator.hasAbility("module:read", "module:read"))
        assertFalse(AbilityEvaluator.hasAbility("[\"module:read\"] trailing", "module:read"))
    }

    @Test
    fun `role authorization uses the canonical exact evaluator`() {
        val role = Role().apply { abilities = "[\"connector:read\"]" }

        assertTrue(role.hasAbility("connector:read"))
        assertFalse(role.hasAbility("read"))
        assertFalse(role.hasAbility("connector"))
    }

    @Test
    fun `user evaluates direct membership and role abilities as exact tokens`() {
        val user = User().apply { abilities = "[\"pipeline:execute\"]" }
        val role = Role().apply { abilities = "[\"module:read\"]" }
        val tenant = Tenant().apply { id = UUID.randomUUID() }
        user.memberships += Membership().apply {
            this.tenant = tenant
            this.abilities = "[\"data:write\"]"
            this.role = role
        }

        assertTrue(user.hasAbility("pipeline:execute", tenant.id!!))
        assertTrue(user.hasAbility("module:read", tenant.id!!))
        assertTrue(user.hasAbility("data:write", tenant.id!!))
        assertFalse(user.hasAbility("execute", tenant.id!!))
        assertFalse(user.hasAbility("read", tenant.id!!))
        assertFalse(user.hasAbility("write", tenant.id!!))
    }
}
