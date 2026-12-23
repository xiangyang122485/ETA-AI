package io.github.mangi.eta.ui.components.pane

import io.github.mangi.eta.ui.model.ConversationModeUi
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationDrawerGroupingTest {
    @Test
    fun pinnedFirstThenRoleChatsThenMainChats() {
        val conversations = listOf(
            summary("main-1"),
            summary("role-1", roleId = "role-dev", roleName = "工程师"),
            summary("pinned-main", pinned = true),
            summary("roleplay-1", characterName = "林岚"),
            summary("pinned-role", roleId = "role-dev", pinned = true),
            summary("main-2"),
        )

        val groups = conversations.groupForDrawer()

        assertEquals(
            listOf(
                ConversationDrawerSection.Pinned,
                ConversationDrawerSection.Roles,
                ConversationDrawerSection.Main,
            ),
            groups.map { it.section },
        )
        assertEquals(listOf("pinned-main", "pinned-role"), groups[0].items.map { it.id })
        assertEquals(listOf("role-1", "roleplay-1"), groups[1].items.map { it.id })
        assertEquals(listOf("main-1", "main-2"), groups[2].items.map { it.id })
    }

    @Test
    fun groupIsOmittedWhenItHasNoConversations() {
        val groups = listOf(summary("main-1"), summary("role-1", roleId = "role-dev")).groupForDrawer()

        assertEquals(
            listOf(ConversationDrawerSection.Roles, ConversationDrawerSection.Main),
            groups.map { it.section },
        )
        assertEquals(emptyList<ConversationDrawerGroup>(), emptyList<ConversationSummaryUi>().groupForDrawer())
    }

    private fun summary(
        id: String,
        pinned: Boolean = false,
        roleId: String? = null,
        roleName: String? = null,
        characterName: String? = null,
    ) = ConversationSummaryUi(
        id = id,
        title = id,
        preview = "",
        timeLabel = "今天",
        updatedAtMillis = 0L,
        mode = ConversationModeUi.Chat,
        isPinned = pinned,
        characterName = characterName,
        roleId = roleId,
        roleName = roleName,
    )
}
