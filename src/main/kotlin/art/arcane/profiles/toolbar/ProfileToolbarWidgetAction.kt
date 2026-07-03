package art.arcane.profiles.toolbar

import art.arcane.profiles.ProfilesService
import art.arcane.profiles.engine.ProfileSwitchEngine
import art.arcane.profiles.engine.SwitchStatus
import art.arcane.profiles.ui.ProfilePopups
import art.arcane.profiles.ui.ProfilePresentation
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.wm.impl.ExpandableComboAction

/**
 * The Profiles dropdown in the new-UI main toolbar, beside the Project and Branch widgets. Built on
 * [ExpandableComboAction] so it renders as a native toolbar combo matching the Project/Branch widgets;
 * the base paints the presentation's text/icon that [update] sets. The dropdown is the shared
 * [ProfilePopups.createMainDropdown]. Live refresh during a switch comes from the engine poking
 * ActivityTracker (see ProfileSwitchEngine.publishStatus), which re-runs [update]. The label is width-
 * capped via [ProfilePresentation.toolbarLabel] so a long name or emoji can't crowd its neighbours.
 */
class ProfileToolbarWidgetAction : ExpandableComboAction(), DumbAware {

    // update() runs on a background thread and may only touch the presentation.
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
        val service = ProfilesService.getInstance()
        when (val status = ProfileSwitchEngine.getInstance().status.value) {
            is SwitchStatus.Switching -> {
                val target = service.findEntry(status.targetProfileName)?.toModel()
                e.presentation.text =
                    "Switching to ${status.targetProfileName.take(ProfilePresentation.TOOLBAR_MAX_LABEL_CHARS)}…"
                e.presentation.icon = target?.let { ProfilePresentation.toolbarIcon(it) } ?: AllIcons.General.User
                e.presentation.description =
                    "Switching to ${status.targetProfileName}: " +
                        "${status.openedCount}/${status.targetCount} open, ${status.closingCount} closing"
            }
            is SwitchStatus.Failed -> {
                val active = service.activeProfileName?.let { service.findEntry(it)?.toModel() }
                e.presentation.text = active?.let { ProfilePresentation.toolbarLabel(it) } ?: "Profiles"
                e.presentation.icon = active?.let { ProfilePresentation.toolbarIcon(it) } ?: AllIcons.General.User
                e.presentation.description =
                    "Last switch failed: ${status.missingCount} not opened, ${status.extraCount} not closed"
            }
            is SwitchStatus.Idle -> {
                val active = status.activeProfileName?.let { service.findEntry(it)?.toModel() }
                e.presentation.text = active?.let { ProfilePresentation.toolbarLabel(it) } ?: "Profiles"
                e.presentation.icon = active?.let { ProfilePresentation.toolbarIcon(it) } ?: AllIcons.General.User
                e.presentation.description =
                    if (active != null) "Active profile: ${active.name}" else "Switch project profiles"
            }
        }
    }

    override fun createPopup(event: AnActionEvent): JBPopup =
        ProfilePopups.createMainDropdown(event.dataContext)
}
