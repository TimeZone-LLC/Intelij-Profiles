package art.arcane.profiles.toolbar

import art.arcane.profiles.ProfilesService
import art.arcane.profiles.engine.ProfileSwitchEngine
import art.arcane.profiles.engine.SwitchStatus
import art.arcane.profiles.ui.ProfilePopups
import art.arcane.profiles.ui.ProfilePresentation
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.accessibility.ScreenReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.Shape
import javax.swing.Icon
import javax.swing.JButton

/**
 * The main-toolbar profile widget: a custom-painted button that mimics the New UI toolbar combo look
 * (label, optional icon, dropdown chevron, hover pill) using only public theme tokens. Rendering is
 * push-based: while in the component hierarchy it collects [ProfileSwitchEngine.status] and repaints
 * ONLY itself on emission, so switch progress never triggers IDE-wide toolbar refreshes. The paint
 * data comes exclusively from [ProfileWidgetModel], which is pinned by plain unit tests.
 *
 * Lifecycle: each frame's toolbar creates its own instance; the status subscription is created in
 * [addNotify] and cancelled in [removeNotify], so closing a frame can never leak a collector.
 */
internal class ProfileWidgetButton : JButton() {

    private var scope: CoroutineScope? = null
    private val failureLatch: FailureLatch = FailureLatch()
    private var activePopup: JBPopup? = null
    private var popupHiddenAtMs: Long = 0L
    private var renderState: WidgetRenderState = WidgetRenderState(
        text = "Profiles",
        tooltip = "Switch project profiles",
        icon = WidgetIcon.Default,
        failed = false,
    )

    init {
        // Match the platform ActionButton focus policy: mouse-first, focusable under a screen reader.
        isFocusable = ScreenReader.isActive()
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        isOpaque = false
        isRolloverEnabled = true
        // The LaF ButtonUI stays installed (mouse/keyboard listeners), so Space/Enter also land here.
        addActionListener { showDropdown() }
        applyRender(renderState)
    }

    override fun addNotify() {
        super.addNotify()
        scope?.cancel()
        val created = CoroutineScope(
            SupervisorJob() + Dispatchers.EDT + ModalityState.any().asContextElement(),
        )
        scope = created
        created.launch {
            // StateFlow emits the current value immediately, so a re-added component self-heals.
            ProfileSwitchEngine.getInstance().status.collect { status: SwitchStatus ->
                failureLatch.accept(status)
                applyRender(renderStateFor(status))
            }
        }
    }

    override fun removeNotify() {
        scope?.cancel()
        scope = null
        super.removeNotify()
    }

    /** Recompute from live services; also the [ProfileToolbarWidgetAction.updateCustomComponent] hook. */
    fun refreshFromServices() {
        applyRender(renderStateFor(ProfileSwitchEngine.getInstance().status.value))
    }

    private fun renderStateFor(status: SwitchStatus): WidgetRenderState {
        val service = ProfilesService.getInstance()
        return ProfileWidgetModel.render(
            status = status,
            latchedFailure = failureLatch.latched,
            activeProfileName = service.activeProfileName,
            findProfile = { name: String -> service.findEntry(name)?.toModel() },
        )
    }

    private fun applyRender(state: WidgetRenderState) {
        if (state == renderState && text == state.text) return
        renderState = state
        text = state.text
        toolTipText = state.tooltip
        // Must go through the getter: the bare `accessibleContext` field is null until first use.
        val accessible = getAccessibleContext()
        accessible.accessibleName = "Profiles: ${state.text}"
        accessible.accessibleDescription = state.tooltip
        revalidate()
        repaint()
    }

    private fun isPopupShowing(): Boolean = activePopup?.isVisible == true

    private fun showDropdown() {
        // The popup auto-closes on the press that lands on an open widget; without this guard the
        // release would immediately reopen it. Hand-rolled (a popup reference plus a hidden
        // timestamp) because the platform's PopupState helper is experimental API.
        if (isPopupShowing()) return
        if (System.currentTimeMillis() - popupHiddenAtMs < REOPEN_SUPPRESS_MS) return
        failureLatch.acknowledge()
        val popup = ProfilePopups.createMainDropdown(DataManager.getInstance().getDataContext(this))
        activePopup = popup
        popup.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) {
                popupHiddenAtMs = System.currentTimeMillis()
                activePopup = null
                repaint()
                refreshFromServices()
            }
        })
        popup.showUnderneathOf(this)
        repaint()
    }

    private fun swingIcon(icon: WidgetIcon): Icon? = when (icon) {
        WidgetIcon.Busy -> AnimatedIcon.Default.INSTANCE
        WidgetIcon.Warning -> AllIcons.General.Warning
        is WidgetIcon.ProfileIcon -> ProfilePresentation.toolbarIcon(icon.profile)
        WidgetIcon.Default -> AllIcons.General.User
        WidgetIcon.None -> null
    }

    override fun paintComponent(g: Graphics) {
        // Deliberately no super call: this component paints itself entirely (transparent over the
        // toolbar, including gradient project headers), while the ButtonUI keeps handling input.
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            paintHoverPill(g2)
            val insets: Insets = dropdownInsets()
            val chevron: Icon = AllIcons.General.ChevronDown
            var x = insets.left
            val icon: Icon? = swingIcon(renderState.icon)
            if (icon != null) {
                icon.paintIcon(this, g2, x, (height - icon.iconHeight) / 2)
                x += icon.iconWidth + JBUI.scale(ICON_TEXT_GAP)
            }
            val chevronX = width - insets.right - chevron.iconWidth
            val textAvailable = chevronX - JBUI.scale(TEXT_CHEVRON_GAP) - x
            if (textAvailable > 0 && renderState.text.isNotEmpty()) {
                val fm = g2.getFontMetrics(font)
                g2.color = if (renderState.failed) NamedColorUtil.getErrorForeground() else FOREGROUND
                g2.font = font
                val baseline = (height - fm.height) / 2 + fm.ascent
                val oldClip: Shape? = g2.clip
                g2.clipRect(x, 0, textAvailable, height)
                g2.drawString(renderState.text, x, baseline)
                g2.clip = oldClip
            }
            chevron.paintIcon(this, g2, chevronX, (height - chevron.iconHeight) / 2)
        } finally {
            g2.dispose()
        }
    }

    private fun paintHoverPill(g2: Graphics2D) {
        val popupShowing = isPopupShowing()
        val highlighted = model.isRollover || model.isPressed || popupShowing
        if (!highlighted) return
        g2.color = if (model.isPressed || popupShowing) PRESSED_BG else HOVER_BG
        val margin = JBUI.scale(PILL_MARGIN)
        val arc = JBUI.CurrentTheme.MainToolbar.Dropdown.hoverArc().get()
        g2.fillRoundRect(margin, margin, width - margin * 2, height - margin * 2, arc, arc)
    }

    /** The New UI dropdown insets, read straight from the theme key (the typed getter is deprecated). */
    private fun dropdownInsets(): Insets = JBUI.insets("MainToolbar.Dropdown.borderInsets", JBUI.insets(5, 10, 5, 6))

    override fun getPreferredSize(): Dimension {
        val insets: Insets = dropdownInsets()
        val fm = getFontMetrics(font)
        val icon: Icon? = swingIcon(renderState.icon)
        val chevron: Icon = AllIcons.General.ChevronDown
        var width = insets.left + insets.right + chevron.iconWidth + JBUI.scale(TEXT_CHEVRON_GAP)
        if (icon != null) {
            width += icon.iconWidth + JBUI.scale(ICON_TEXT_GAP)
        }
        if (renderState.text.isNotEmpty()) {
            width += fm.stringWidth(renderState.text)
        }
        val maxWidth = JBUI.scale(JBUI.getInt("MainToolbar.Dropdown.maxWidth", 350))
        val height = maxOf(fm.height, icon?.iconHeight ?: 0, chevron.iconHeight) + insets.top + insets.bottom
        return Dimension(minOf(width, maxWidth), height)
    }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getMaximumSize(): Dimension = preferredSize

    private companion object {
        // Native New UI dropdown tokens with public fallbacks for themes that don't define them.
        val HOVER_BG: Color = JBColor.namedColor(
            "MainToolbar.Dropdown.hoverBackground",
            JBUI.CurrentTheme.ActionButton.hoverBackground(),
        )
        val PRESSED_BG: Color = JBColor.namedColor(
            "MainToolbar.Dropdown.hoverBackground",
            JBUI.CurrentTheme.ActionButton.pressedBackground(),
        )
        val FOREGROUND: Color = JBColor.namedColor("MainToolbar.Dropdown.foreground", JBColor.foreground())
        const val ICON_TEXT_GAP: Int = 4
        const val TEXT_CHEVRON_GAP: Int = 4
        const val PILL_MARGIN: Int = 2

        /** Clicks landing within this window of the popup closing are the toggle press, not a reopen. */
        const val REOPEN_SUPPRESS_MS: Long = 200L
    }
}
