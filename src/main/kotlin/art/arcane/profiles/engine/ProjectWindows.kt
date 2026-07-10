package art.arcane.profiles.engine

import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.wm.WindowManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.Collections
import java.util.WeakHashMap

/**
 * Every platform window/project primitive the engine needs, in one place. Identity is canonical
 * real-path based (see [canonicalKey]); opening is dedup-then-open so an already-open project is
 * focused rather than duplicated; closing uses the standard public close path (saves everything,
 * honors close vetoes). Only public, non-deprecated platform API is used.
 */
internal interface ProjectWindowHandle {
    val name: String
    val isDisposed: Boolean
}

/** Result of a [ProjectWindowGateway.close] attempt. */
internal enum class CloseOutcome {
    /** The project was closed and disposed (or was already disposed). */
    Closed,

    /** The platform declined the close (a canClose veto, an unsaved-state refusal, or an error). */
    Refused,
}

internal interface ProjectWindowGateway {
    fun liveProjects(): List<ProjectWindowHandle>
    fun keyOf(project: ProjectWindowHandle): String?
    fun openByKey(): Map<String, ProjectWindowHandle>

    /**
     * Open [path] in its own frame and await frame settle. [key] is the precomputed canonical key of
     * [path] (from [ResolvedTarget.targetsByKey]) so the gateway never re-resolves it.
     */
    suspend fun openInOwnFrame(path: Path, key: String): ProjectWindowHandle?

    /**
     * Standard public close: saves documents and settings, runs canClose handlers (which may show a
     * modal the user answers), disposes on success. Callers must NOT wrap this in a coroutine
     * timeout: the close runs synchronously on the EDT, so a timeout cannot preempt it — it would
     * only detach the caller from a still-running close, racing the platform and breaking the
     * one-close-at-a-time invariant. A veto modal legitimately blocks until answered.
     */
    suspend fun close(project: ProjectWindowHandle): CloseOutcome
    suspend fun focus(project: ProjectWindowHandle)
    suspend fun withSwitchProgress(project: ProjectWindowHandle, title: String, action: suspend () -> Unit)
}

internal object ProjectWindows : ProjectWindowGateway {

    private val LOG = Logger.getInstance(ProjectWindows::class.java)

    private data class IdeProjectHandle(val project: Project) : ProjectWindowHandle {
        override val name: String get() = project.name
        override val isDisposed: Boolean get() = project.isDisposed
    }

    /**
     * Project -> canonical key. A live [Project]'s basePath is immutable, so this mapping can never
     * go stale from opens/closes — freshness of the open SET still comes from re-reading
     * [ProjectManager.getOpenProjects] on every scan. Weak keys let disposed projects be collected.
     * Accepted limitation: renaming a project's directory on disk while it is open yields a stale
     * key until the project is reopened.
     */
    private val keyCache: MutableMap<Project, String> = Collections.synchronizedMap(WeakHashMap())

    private fun rawLiveProjects(): List<Project> =
        ProjectManager.getInstance().openProjects.filter { !it.isDisposed && !it.isDefault }

    /** Currently open, real (non-default, non-disposed) projects — the reconciler's ground truth. */
    override fun liveProjects(): List<ProjectWindowHandle> = rawLiveProjects().map(::IdeProjectHandle)

    /** Canonical key of an open [project] (its folder real-path), or null if it has no base dir. */
    private fun keyOfProject(project: Project): String? {
        keyCache[project]?.let { return it }
        val base = project.basePath ?: return null
        val key = runCatching { canonicalKey(Path.of(base)) }.getOrNull() ?: return null
        keyCache[project] = key
        return key
    }

    override fun keyOf(project: ProjectWindowHandle): String? =
        (project as? IdeProjectHandle)?.project?.let(::keyOfProject)

    /** Live projects indexed by canonical key (first wins). Projects with no base dir are excluded. */
    override fun openByKey(): Map<String, ProjectWindowHandle> {
        val map = LinkedHashMap<String, ProjectWindowHandle>()
        for (project in rawLiveProjects()) {
            val key = keyOfProject(project) ?: continue
            map.putIfAbsent(key, IdeProjectHandle(project))
        }
        return map
    }

    /**
     * Open [path] in its OWN window and await it settling (frame showing + native tab reconciliation
     * flushed), so the engine's serial loop constructs frames/tabs one at a time. If a project for
     * that folder is already open, focus it and return it. Returns null if the open failed.
     */
    override suspend fun openInOwnFrame(path: Path, key: String): ProjectWindowHandle? {
        openByKey()[key]?.let {
            focus(it)
            return it
        }
        val task = OpenProjectTask.build().withForceOpenInNewFrame(true)
        val opened = try {
            openAsync(path, task)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            LOG.warn("Profiles: open failed for $path", e)
            null
        } ?: return null
        awaitFrameSettled(opened)
        return IdeProjectHandle(opened)
    }

    /**
     * Forced-new-frame open, public API only: direct open for known projects, then open/import for
     * folders never opened on this machine (e.g. a profile imported from elsewhere, no `.idea`).
     */
    private suspend fun openAsync(path: Path, task: OpenProjectTask): Project? {
        val direct = try {
            ProjectManagerEx.getInstanceEx().openProjectAsync(path, task)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            LOG.debug("Profiles: direct project open failed for $path; falling back to open/import", e)
            null
        }
        return direct ?: ProjectUtil.openOrImportAsync(path, task)
    }

    /**
     * Let the just-opened [project]'s frame settle before the next open starts. First wait (bounded)
     * for the project frame to actually be showing — the real precondition for the platform's native
     * window/tab reconciliation — then drain the EDT twice so the reconciliation work the open posted
     * via invokeLater (and anything that first batch itself posted) runs to completion. Serial
     * opening plus this settle is what stops the meshed toolbar/tabs.
     */
    private suspend fun awaitFrameSettled(project: Project) {
        if (project.isDisposed) return
        val deadlineNanos = System.nanoTime() + FRAME_SETTLE_TIMEOUT_NANOS
        while (System.nanoTime() < deadlineNanos) {
            if (project.isDisposed) return
            val showing = withContext(Dispatchers.EDT) {
                WindowManager.getInstance().getFrame(project)?.isShowing == true
            }
            if (showing) break
            delay(FRAME_POLL_MS)
        }
        withContext(Dispatchers.EDT) { /* drain EDT: run tab reconciliation queued during open */ }
        withContext(Dispatchers.EDT) { /* drain again: run anything the first drain scheduled */ }
    }

    /**
     * Close [project] via the standard public path. [ProjectManager.closeAndDispose] saves all
     * documents and project settings itself and runs canClose vetoes before disposing, so no
     * pre-save is needed here. Runs on the EDT (the platform close asserts write-intent access).
     */
    override suspend fun close(project: ProjectWindowHandle): CloseOutcome {
        val ideProject = (project as? IdeProjectHandle)?.project ?: return CloseOutcome.Refused
        if (ideProject.isDisposed) return CloseOutcome.Closed
        return withContext(Dispatchers.EDT) {
            if (ideProject.isDisposed) return@withContext CloseOutcome.Closed
            try {
                if (ProjectManager.getInstance().closeAndDispose(ideProject)) {
                    CloseOutcome.Closed
                } else {
                    CloseOutcome.Refused
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                LOG.warn("Profiles: close failed for ${ideProject.name}", e)
                CloseOutcome.Refused
            }
        }
    }

    override suspend fun focus(project: ProjectWindowHandle) {
        val ideProject = (project as? IdeProjectHandle)?.project ?: return
        if (ideProject.isDisposed) return
        withContext(Dispatchers.EDT) {
            try {
                val frame = WindowManager.getInstance().getFrame(ideProject) ?: return@withContext
                frame.toFront()
                frame.requestFocus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                LOG.warn("Profiles: focus failed for ${ideProject.name}", e)
            }
        }
    }

    override suspend fun withSwitchProgress(
        project: ProjectWindowHandle,
        title: String,
        action: suspend () -> Unit,
    ) {
        val ideProject = (project as? IdeProjectHandle)?.project
        if (ideProject == null || ideProject.isDisposed) {
            action()
        } else {
            withBackgroundProgress(ideProject, title, false) {
                action()
            }
        }
    }

    private const val FRAME_POLL_MS = 50L
    private const val FRAME_SETTLE_TIMEOUT_NANOS = 2_000_000_000L
}
