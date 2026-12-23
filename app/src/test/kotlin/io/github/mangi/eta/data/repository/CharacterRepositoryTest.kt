package io.github.mangi.eta.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.util.Base64
import io.github.mangi.eta.agent.roleplay.CharacterCardCodec
import io.github.mangi.eta.agent.roleplay.UserPersona
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.EtaDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CharacterRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        context.getSharedPreferences("eta_roleplay", 0).edit().clear().commit()
        CharacterRepository.initialize(context)
    }

    @After
    fun tearDown() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @Test
    fun largeCardsPersonaAndConversationBindingsUseChunkedStorage() = runBlocking {
        val description = "山与海😀".repeat(30_000)
        val profile = CharacterRepository.create(CharacterCardCodec.create("角色").withEdits(description = description))
        CharacterRepository.savePersona(UserPersona("旅人", description))
        assertEquals(description, CharacterRepository.get(profile.id)?.card?.description)
        assertEquals(description, CharacterRepository.binding(profile.id).userDescription)
        val dao = EtaDatabase.get(context).conversationDao()
        val row = ConversationEntity("session", "角色会话", false, roleplayJson = description,
            revisionsJson = description, createdAt = 1, updatedAt = 2)
        dao.insertConversations(listOf(row))
        assertEquals(description, dao.roleplayJson(row.id))
        assertEquals(description, dao.conversationEntities().single().revisionsJson)
        EtaDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT card_json FROM roleplay_characters WHERE id = ?", arrayOf(profile.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.getString(0).startsWith("@eta:chunks:v1:"))
        }
        val copy = CharacterRepository.duplicate(profile.id)
        assertEquals(description, copy.card.description)
        CharacterRepository.delete(profile.id)
        assertEquals(null, CharacterRepository.get(profile.id))
        assertEquals(listOf(copy.id), CharacterRepository.list().map { it.id })
        // 删除角色后已有会话及其角色快照仍然保留。
        assertEquals(description, dao.roleplayJson(row.id))
    }

    @Test
    fun defaultCharacterSeedsOnlyIntoEmptyLibraryAndNeverResurrects() = runBlocking {
        CharacterRepository.ensureDefaultCharacter()
        assertEquals(listOf("小满"), CharacterRepository.list().map { it.card.name })
        CharacterRepository.ensureDefaultCharacter()
        assertEquals(1, CharacterRepository.list().size)
        CharacterRepository.delete(CharacterRepository.list().single().id)
        CharacterRepository.ensureDefaultCharacter()
        assertEquals(emptyList<String>(), CharacterRepository.list().map { it.id })
        // 用户主动恢复时不受播种标记限制。
        CharacterRepository.createDefaultCharacter()
        assertEquals(listOf("小满"), CharacterRepository.list().map { it.card.name })
    }

    @Test
    fun avatarValidationUsesTheExplicitBackupContextWhenRepositoryIsRebound() {
        val exportedRoot = temporaryFolder.newFolder("exported-app")
        val otherRoot = temporaryFolder.newFolder("other-app")
        val avatar = File(exportedRoot, "roleplay/character/avatar.png").apply {
            parentFile!!.mkdirs()
            writeBytes(Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMwdgn9DwADRgHM73L1cQAAAABJRU5ErkJggg==",
            ))
        }
        val exportContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = exportedRoot
        }
        val otherContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = otherRoot
        }

        try {
            CharacterRepository.initialize(otherContext)

            assertTrue(CharacterRepository.avatarBytes(avatar.absolutePath, exportContext)!!.isNotEmpty())
            assertThrows(IllegalArgumentException::class.java) {
                CharacterRepository.avatarBytes(avatar.absolutePath, otherContext)
            }
        } finally {
            CharacterRepository.initialize(context)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun invalidAvatarDoesNotPartiallySaveEditedCard() = runBlocking {
        val profile = CharacterRepository.create(CharacterCardCodec.create("原角色"))
        var failed = false
        try {
            CharacterRepository.save(profile.copy(card = profile.card.withEdits(name = "修改后")), "不是图片".toByteArray())
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals("原角色", CharacterRepository.get(profile.id)?.card?.name)
    }
}
