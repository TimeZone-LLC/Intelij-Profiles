package art.arcane.profiles.toolbar

import art.arcane.profiles.engine.SwitchStatus
import art.arcane.profiles.model.Profile
import art.arcane.profiles.ui.ProfilePresentation

/** Which glyph [ProfileWidgetButton] paints left of the text. */
internal sealed interface WidgetIcon {
    /** Indeterminate spinner while a switch is running. */
    data object Busy : WidgetIcon

    /** Warning glyph while a failed switch is latched. */
    data object Warning : WidgetIcon

    /** The profile's own built-in icon. */
    data class ProfileIcon(val profile: Profile) : WidgetIcon

    /** Neutral fallback when no profile is active. */
    data object Default : WidgetIcon

    /** No Swing icon: the label already carries the profile's emoji. */
    data object None : WidgetIcon
}

/** Everything the widget paints, as pure data (unit-testable without an IDE). */
internal data class WidgetRenderState(
    val text: String,
    val tooltip: String,
    val icon: WidgetIcon,
    val failed: Boolean,
)

/**
 * Latches a [SwitchStatus.Failed] emission so it stays visible even though the engine immediately
 * follows Failed with Idle (see ProfileSwitchEngine.publishFailureThenIdle). Cleared by the next
 * Switching emission or by [acknowledge] (the user opening the dropdown).
 */
internal class FailureLatch {
    var latched: SwitchStatus.Failed? = null
        private set

    fun accept(status: SwitchStatus): SwitchStatus.Failed? {
        when (status) {
            is SwitchStatus.Failed -> latched = status
            is SwitchStatus.Switching -> latched = null
            is SwitchStatus.Idle -> Unit
        }
        return latched
    }

    fun acknowledge() {
        latched = null
    }
}

/**
 * Pure [SwitchStatus] to [WidgetRenderState] mapping for the main-toolbar widget. Platform-free on
 * purpose: no com.intellij imports, so every rendering decision is pinned by plain JUnit tests.
 */
internal object ProfileWidgetModel {

    fun render(
        status: SwitchStatus,
        latchedFailure: SwitchStatus.Failed?,
        activeProfileName: String?,
        findProfile: (String) -> Profile?,
    ): WidgetRenderState {
        if (status is SwitchStatus.Switching) {
            return WidgetRenderState(
                text = ProfilePresentation.switchingLabel(status),
                tooltip = ProfilePresentation.switchingTooltip(status),
                icon = WidgetIcon.Busy,
                failed = false,
            )
        }
        val failure: SwitchStatus.Failed? = latchedFailure ?: status as? SwitchStatus.Failed
        val activeName: String? = (status as? SwitchStatus.Idle)?.activeProfileName ?: activeProfileName
        val active: Profile? = activeName?.let(findProfile)
        val text: String = active?.let { ProfilePresentation.toolbarLabel(it) } ?: "Profiles"
        if (failure != null) {
            return WidgetRenderState(
                text = text,
                tooltip = "Last switch to ${failure.targetProfileName} failed: " +
                    "${failure.missingCount} not opened, ${failure.extraCount} not closed",
                icon = WidgetIcon.Warning,
                failed = true,
            )
        }
        val icon: WidgetIcon = when {
            active == null -> WidgetIcon.Default
            ProfilePresentation.emoji(active) != null -> WidgetIcon.None
            else -> WidgetIcon.ProfileIcon(active)
        }
        return WidgetRenderState(
            text = text,
            tooltip = if (active != null) "Active profile: ${active.name}" else "Switch project profiles",
            icon = icon,
            failed = false,
        )
    }
}
