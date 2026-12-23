package io.github.mangi.eta.ui.screens.skills

import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.ui.model.SkillItemUi
import io.github.mangi.eta.ui.model.canDeleteUserSkill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSkillsScreenStateTest {
    @Test
    fun pluginSkillsAreSeparateAndOnlyAuthorizedEntriesAreVisible() {
        val skills = listOf(
            skill(source = "builtin"),
            skill(source = "user"),
            skill(source = "plugin:demo"),
            skill(source = "plugin:revoked", enabled = false),
        )

        assertEquals(2, skills.count { it.isPluginSkill() })
        assertEquals(
            listOf("builtin", "user", "plugin:demo"),
            visibleInstalledSkills(skills).map { it.source },
        )
        assertFalse(skills[2].canDeleteUserSkill)
        assertFalse(skills[3].canDeleteUserSkill)
    }

    @Test
    fun pluginSourceIsNotConfusedWithDiskSkillSources() {
        assertTrue(skill("plugin:demo").isPluginSkill())
        assertFalse(skill("builtin").isPluginSkill())
        assertFalse(skill("user").isPluginSkill())
    }

    private fun skill(source: String, enabled: Boolean = true) = SkillItemUi(
        id = source,
        name = source,
        description = "test",
        source = source,
        enabled = enabled,
        installed = true,
        capabilities = emptyList(),
    )
}
