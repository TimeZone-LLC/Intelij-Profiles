package art.arcane.profiles.toolbar

import art.arcane.profiles.engine.SwitchStatus
import art.arcane.profiles.model.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileWidgetModelTest {

    private val work: Profile = Profile(name = "Work", icon = "star", projectPaths = listOf("/a", "/b"))
    private val home: Profile = Profile(name = "Home", icon = "🏠", projectPaths = listOf("/h"))

    private fun find(vararg profiles: Profile): (String) -> Profile? =
        { name: String -> profiles.firstOrNull { it.name == name } }

    private fun render(
        status: SwitchStatus,
        latched: SwitchStatus.Failed? = null,
        activeProfileName: String? = null,
        vararg profiles: Profile,
    ): WidgetRenderState = ProfileWidgetModel.render(status, latched, activeProfileName, find(*profiles))

    @Test
    fun idleWithActiveProfileRendersLabelAndProfileIcon() {
        val state = render(SwitchStatus.Idle("Work"), profiles = arrayOf(work))
        assertEquals("Work", state.text)
        assertEquals("Active profile: Work", state.tooltip)
        assertEquals(WidgetIcon.ProfileIcon(work), state.icon)
        assertFalse(state.failed)
    }

    @Test
    fun idleWithEmojiProfileRendersNoSwingIcon() {
        val state = render(SwitchStatus.Idle("Home"), profiles = arrayOf(home))
        assertTrue("text='${state.text}'", state.text.endsWith("Home"))
        assertEquals(WidgetIcon.None, state.icon)
    }

    @Test
    fun idleWithoutActiveProfileRendersDefault() {
        val state = render(SwitchStatus.Idle(null))
        assertEquals("Profiles", state.text)
        assertEquals("Switch project profiles", state.tooltip)
        assertEquals(WidgetIcon.Default, state.icon)
        assertFalse(state.failed)
    }

    @Test
    fun idleWithUnknownActiveProfileRendersDefault() {
        val state = render(SwitchStatus.Idle("Gone"))
        assertEquals("Profiles", state.text)
        assertEquals(WidgetIcon.Default, state.icon)
    }

    @Test
    fun switchingRendersBusyWithLiveCounts() {
        val state = render(SwitchStatus.Switching("Work", 2, 5, 1), profiles = arrayOf(work))
        assertEquals("Switching to Work…", state.text)
        assertEquals("Switching to Work: 2/5 open, 1 closing", state.tooltip)
        assertEquals(WidgetIcon.Busy, state.icon)
        assertFalse(state.failed)
    }

    @Test
    fun switchingToUnknownProfileStillRendersLabel() {
        val state = render(SwitchStatus.Switching("Mystery", 0, 1, 0))
        assertEquals("Switching to Mystery…", state.text)
        assertEquals(WidgetIcon.Busy, state.icon)
    }

    @Test
    fun latchedFailureRendersWarningAndErrorState() {
        val failure = SwitchStatus.Failed("Work", missingCount = 2, extraCount = 1)
        val state = render(SwitchStatus.Idle("Home"), latched = failure, activeProfileName = "Home", profiles = arrayOf(home))
        assertTrue("text='${state.text}'", state.text.endsWith("Home"))
        assertEquals("Last switch to Work failed: 2 not opened, 1 not closed", state.tooltip)
        assertEquals(WidgetIcon.Warning, state.icon)
        assertTrue(state.failed)
    }

    @Test
    fun latchedFailureWithoutActiveProfileFallsBackToDefaultText() {
        val failure = SwitchStatus.Failed("Work", missingCount = 1, extraCount = 0)
        val state = render(SwitchStatus.Idle(null), latched = failure)
        assertEquals("Profiles", state.text)
        assertEquals(WidgetIcon.Warning, state.icon)
        assertTrue(state.failed)
    }

    @Test
    fun failedStatusRendersFailureEvenWithoutLatch() {
        val state = render(SwitchStatus.Failed("Work", 1, 1), activeProfileName = "Home", profiles = arrayOf(home))
        assertEquals(WidgetIcon.Warning, state.icon)
        assertTrue(state.failed)
    }

    @Test
    fun switchingRendersBusyEvenWhenFailureIsLatched() {
        val failure = SwitchStatus.Failed("Old", 1, 0)
        val state = render(SwitchStatus.Switching("Work", 0, 2, 0), latched = failure, profiles = arrayOf(work))
        assertEquals(WidgetIcon.Busy, state.icon)
        assertFalse(state.failed)
    }

    @Test
    fun failureLatchSurvivesImmediateIdle() {
        val latch = FailureLatch()
        val failure = SwitchStatus.Failed("Work", 1, 0)
        latch.accept(failure)
        latch.accept(SwitchStatus.Idle("Home"))
        assertEquals(failure, latch.latched)
    }

    @Test
    fun failureLatchClearedBySwitching() {
        val latch = FailureLatch()
        latch.accept(SwitchStatus.Failed("Work", 1, 0))
        latch.accept(SwitchStatus.Switching("Home", 0, 1, 0))
        assertNull(latch.latched)
    }

    @Test
    fun failureLatchClearedByAcknowledge() {
        val latch = FailureLatch()
        latch.accept(SwitchStatus.Failed("Work", 1, 0))
        latch.acknowledge()
        assertNull(latch.latched)
    }

    @Test
    fun failureLatchAcceptReturnsCurrentLatch() {
        val latch = FailureLatch()
        val failure = SwitchStatus.Failed("Work", 1, 0)
        assertEquals(failure, latch.accept(failure))
        assertEquals(failure, latch.accept(SwitchStatus.Idle(null)))
        assertNull(latch.accept(SwitchStatus.Switching("X", 0, 1, 0)))
    }
}
