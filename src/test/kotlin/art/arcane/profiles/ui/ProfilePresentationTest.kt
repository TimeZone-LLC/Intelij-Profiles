package art.arcane.profiles.ui

import art.arcane.profiles.engine.SwitchStatus
import art.arcane.profiles.model.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePresentationTest {

    private fun profile(name: String, icon: String? = null) =
        Profile(name = name, icon = icon, projectPaths = emptyList())

    @Test
    fun shortNameIsReturnedUnchanged() {
        assertEquals("Work", ProfilePresentation.toolbarLabel(profile("Work")))
    }

    @Test
    fun longNameIsEllipsizedToMaxChars() {
        val label = ProfilePresentation.toolbarLabel(profile("A really really long profile name"), maxChars = 10)
        assertTrue("label='$label'", label.length <= 10)
        assertTrue("label='$label'", label.endsWith("…"))
    }

    @Test
    fun emojiProfileGetsSingleGraphemePrefix() {
        // A ZWJ family emoji is several code points but ONE grapheme; only that grapheme should prefix.
        val label = ProfilePresentation.toolbarLabel(profile("Home", icon = "👨‍👩‍👧 extra"))
        assertTrue("label='$label'", label.endsWith("Home"))
        assertTrue("label='$label'", label.startsWith("👨‍👩‍👧 "))
    }

    @Test
    fun builtInIconKeyAddsNoEmojiPrefix() {
        // "star" is a built-in ProfileIcon key, so emoji() returns null -> no prefix.
        assertEquals("Fav", ProfilePresentation.toolbarLabel(profile("Fav", icon = "star")))
    }

    @Test
    fun toolbarIconIsNullForEmojiProfile() {
        assertNull(ProfilePresentation.toolbarIcon(profile("Home", icon = "🏠")))
    }

    @Test
    fun switchingLabelShowsShortTargetNameWithProgressEllipsis() {
        val status = SwitchStatus.Switching("Work", openedCount = 1, targetCount = 3, closingCount = 2)
        assertEquals("Switching to Work…", ProfilePresentation.switchingLabel(status))
    }

    @Test
    fun switchingLabelCapsLongTargetName() {
        val status = SwitchStatus.Switching("A really really long profile name", 0, 5, 0)
        val label = ProfilePresentation.switchingLabel(status, maxChars = 10)
        assertTrue("label='$label'", label.startsWith("Switching to "))
        assertTrue("label='$label'", label.endsWith("…"))
        val namePortion = label.removePrefix("Switching to ").removeSuffix("…")
        assertTrue("name='$namePortion'", namePortion.length <= 10)
    }

    @Test
    fun switchingTooltipShowsLiveCounts() {
        val status = SwitchStatus.Switching("Work", openedCount = 2, targetCount = 5, closingCount = 1)
        assertEquals("Switching to Work: 2/5 open, 1 closing", ProfilePresentation.switchingTooltip(status))
    }
}
