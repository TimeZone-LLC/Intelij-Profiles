package art.arcane.profiles.toolbar

import art.arcane.profiles.ui.ProfilePopups
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.project.DumbAware
import javax.swing.JComponent

/**
 * The Profiles dropdown in the new-UI main toolbar, beside the Project and Branch widgets. Built on
 * the public [CustomComponentAction] so the plugin stays off unstable impl-package toolbar classes.
 * All rendering and the live switch-status subscription live in [ProfileWidgetButton]; this action
 * only supplies the component, toggles visibility with the project context, and serves Find Action
 * invocations. One-shot profile edits (rename, icon change) reach the widget through
 * [updateCustomComponent], which the toolbar re-runs on activity.
 */
class ProfileToolbarWidgetAction : AnAction(), CustomComponentAction, DumbAware {

    // update() runs on a background thread and may only touch the presentation.
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    // Toolbar clicks are handled by the component itself; this is the Find Action / keyboard path.
    override fun actionPerformed(e: AnActionEvent) {
        ProfilePopups.createMainDropdown(e.dataContext).showInBestPositionFor(e.dataContext)
    }

    override fun createCustomComponent(presentation: Presentation, place: String): JComponent =
        ProfileWidgetButton()

    override fun updateCustomComponent(component: JComponent, presentation: Presentation) {
        val button = component as? ProfileWidgetButton ?: return
        button.isVisible = presentation.isVisible
        button.refreshFromServices()
    }
}
