package art.arcane.profiles.engine

import art.arcane.profiles.Notifications
import art.arcane.profiles.ProfilesService
import art.arcane.profiles.model.Profile
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

internal interface ProfileSwitchStore {
    var activeProfileName: String?
    fun hasProfile(name: String): Boolean
}

internal data class ProfileSwitchDependencies(
    val windows: ProjectWindowGateway,
    val store: ProfileSwitchStore,
    val notify: (String, NotificationType) -> Unit,
    val isApplicationDisposed: () -> Boolean,
    val pathExists: (Path) -> Boolean,
) {
    companion object {
        fun ide(): ProfileSwitchDependencies =
            ProfileSwitchDependencies(
                windows = ProjectWindows,
                store = object : ProfileSwitchStore {
                    override var activeProfileName: String?
                        get() = ProfilesService.getInstance().activeProfileName
                        set(value) {
                            ProfilesService.getInstance().activeProfileName = value
                        }

                    override fun hasProfile(name: String): Boolean = ProfilesService.getInstance().hasProfile(name)
                },
                notify = Notifications::show,
                isApplicationDisposed = { ApplicationManager.getApplication().isDisposed },
                pathExists = { Files.isDirectory(it) },
            )
    }
}

/**
 * Declarative, level-triggered profile-switch engine.
 *
 * A switch publishes a single desired profile; one long-lived consumer drives the live set of open
 * projects toward that profile's project set: it re-reads ground truth each pass, opens/focuses the
 * primary first, closes extras one at a time, then opens remaining targets one at a time. Rapid
 * switching coalesces to the last pick (StateFlow + collectLatest) and cancels the superseded pass.
 * The primary is opened before anything is closed, so the open-window count never hits zero (no IDE
 * quit / Welcome flash); if the primary can't open, nothing is closed.
 *
 * Each pass takes ONE ground-truth scan and then maintains it as a ledger while it works, so
 * progress updates cost nothing; canonical keys are resolved once per target and cached per open
 * project. Closes use the standard public close path and can be REFUSED (a canClose veto, unsaved
 * state the user declines to drop); a refusal is sticky for the current switch — never re-prompted —
 * and surfaces as a "did not fully apply" warning while the active profile stays unchanged.
 *
 * Switching to an EMPTY profile (no projects, or none that still exist) leaves the open windows
 * unchanged and notifies — it never closes everything to nothing. The active profile label is
 * committed only after the final reconcile confirms convergence.
 */
@Service(Service.Level.APP)
class ProfileSwitchEngine {

    private val log = Logger.getInstance(ProfileSwitchEngine::class.java)
    private val dependencies: ProfileSwitchDependencies

    private data class SwitchRequest(val profile: Profile, val gen: Long)

    private val desired = MutableStateFlow<SwitchRequest?>(null)
    private val _status: MutableStateFlow<SwitchStatus>
    val status: StateFlow<SwitchStatus>

    // Monotonic id so re-selecting the active profile still emits (defeats StateFlow conflation),
    // letting the user re-assert/repair a profile whose window they manually closed.
    private val gen = AtomicLong(0)

    constructor(scope: CoroutineScope) : this(scope, ProfileSwitchDependencies.ide())

    internal constructor(scope: CoroutineScope, dependencies: ProfileSwitchDependencies) {
        this.dependencies = dependencies
        _status = MutableStateFlow(SwitchStatus.Idle(dependencies.store.activeProfileName))
        status = _status.asStateFlow()
        scope.launch {
            desired.filterNotNull().collectLatest { request ->
                try {
                    reconcile(request)
                } catch (e: CancellationException) {
                    throw e // a newer switch superseded this one — let it cancel cleanly
                } catch (e: Throwable) {
                    log.warn("Profiles: reconcile failed for '${request.profile.name}'", e)
                    if (isCurrent(request)) publishStatus(SwitchStatus.Idle(dependencies.store.activeProfileName))
                }
            }
        }
    }

    /** Entry point (called on the EDT from the toolbar / actions). Non-blocking. */
    fun requestSwitch(profile: Profile) {
        val request = SwitchRequest(profile, gen.incrementAndGet())
        desired.value = request // last-wins; supersedes in-flight
        publishStatus(
            SwitchStatus.Switching(
                targetProfileName = profile.name,
                openedCount = 0,
                targetCount = profile.projectPaths.size,
                closingCount = 0,
            ),
        )
    }

    private suspend fun reconcile(request: SwitchRequest) {
        if (dependencies.isApplicationDisposed()) return
        val profile = request.profile

        val resolved = withContext(Dispatchers.IO) {
            TargetResolver.resolve(profile.projectPaths, dependencies.pathExists)
        }
        if (!isCurrent(request)) return

        if (resolved.targetsByKey.isEmpty()) {
            // An empty profile (or one whose paths are all gone) must NOT close your open windows —
            // switching to "nothing" and emptying the IDE is never useful. Leave the windows as they
            // are and explain.
            val why = if (profile.projectPaths.isEmpty()) {
                "has no projects"
            } else {
                "has no projects that still exist on disk"
            }
            notify(
                "Profile \"${profile.name}\" $why — nothing to switch to. Your open projects were left " +
                    "unchanged; add projects via the Profiles dropdown → Manage Profiles.",
                NotificationType.WARNING,
            )
            if (isCurrent(request)) publishStatus(SwitchStatus.Idle(dependencies.store.activeProfileName))
            return
        }

        if (resolved.missing.isNotEmpty()) notifyMissing(profile.name, resolved.missing)

        val result = reconcilePasses(request, profile.name, resolved.targetsByKey)
        if (!isCurrent(request)) return
        if (result.converged) {
            commitActive(profile.name)
        } else {
            log.warn(
                "Profiles: '${profile.name}' not converged in $MAX_PASSES passes; " +
                    "missing=${result.missingKeys} extras=${result.extraNames}",
            )
            notify(
                "Profile \"${profile.name}\" did not fully apply: " +
                    "${result.missingKeys.size} not opened, ${result.extraNames.size} not closed.",
                NotificationType.WARNING,
            )
            publishFailureThenIdle(request, profile.name, result.missingKeys.size, result.extraNames.size)
        }
    }

    private suspend fun reconcilePasses(
        request: SwitchRequest,
        profileName: String,
        targetByKey: LinkedHashMap<String, Path>,
    ): ConvergenceResult {
        val targetKeys: List<String> = targetByKey.keys.toList()
        val primaryKey: String = targetKeys.first()
        val primaryPath: Path = targetByKey.getValue(primaryKey)

        // Sticky for this switch request: a refused close is never re-attempted (no modal spam
        // across passes). A new requestSwitch starts with clean slates.
        val refusedCloseKeys = HashSet<String>()
        val refusedNullKey = HashSet<ProjectWindowHandle>()

        repeat(MAX_PASSES) {
            // The pass's SINGLE ground-truth scan; openByKey then serves as the pass's mutable
            // ledger, updated as opens/closes complete (level-triggered freshness comes from the
            // next pass's re-scan, not from re-scanning per operation).
            val openByKey = LinkedHashMap(dependencies.windows.openByKey())
            val nullKeyExtras = dependencies.windows.liveProjects()
                .filter { dependencies.windows.keyOf(it) == null }
            val plan = ReconcilePlanner.plan(targetKeys, openByKey.keys)

            val pendingCloseKeys = plan.toCloseKeys.filter { it !in refusedCloseKeys }
            val pendingNullExtras = nullKeyExtras.filter { it !in refusedNullKey }
            if (plan.toOpenKeys.isEmpty() && pendingCloseKeys.isEmpty() && pendingNullExtras.isEmpty()) {
                // Nothing actionable left. Either truly converged, or only refused closes remain —
                // report ground truth from this pass's scan either way.
                val stillExtra = plan.toCloseKeys + nullKeyExtras.map { it.name }
                if (stillExtra.isEmpty()) {
                    openByKey[primaryKey]?.let { dependencies.windows.focus(it) }
                }
                return ConvergenceResult(emptyList(), stillExtra)
            }

            // PHASE A — open/focus the primary FIRST. If it can't open, leave every window untouched
            // this pass (never close anything without the new primary live) and retry next pass.
            val primary = openByKey[primaryKey] ?: dependencies.windows.openInOwnFrame(primaryPath, primaryKey)
            if (primary == null || primary.isDisposed) {
                log.warn("Profiles: could not open primary $primaryPath; leaving windows unchanged this pass")
                return@repeat
            }
            openByKey[primaryKey] = primary
            dependencies.windows.focus(primary)

            val progress = PassProgress(
                opened = targetKeys.count { it in openByKey },
                closing = pendingCloseKeys.size + pendingNullExtras.size,
            )
            publishSwitching(request, profileName, targetKeys.size, progress)

            // PHASES B-C under a progress indicator hosted on the PRIMARY (a surviving target), so the
            // progress can never abort its own switch by hosting on a project we're about to close.
            val state = PassState(
                targetByKey = targetByKey,
                primaryKey = primaryKey,
                primary = primary,
                openByKey = openByKey,
                plan = plan,
                pendingCloseKeys = pendingCloseKeys,
                pendingNullExtras = pendingNullExtras,
                refusedCloseKeys = refusedCloseKeys,
                refusedNullKey = refusedNullKey,
                progress = progress,
            )
            dependencies.windows.withSwitchProgress(primary, "Switching to $profileName") {
                applyPass(request, profileName, state)
            }
        }

        val result = convergenceResult(targetKeys, targetByKey)
        if (result.converged) {
            dependencies.windows.openByKey()[primaryKey]?.let { dependencies.windows.focus(it) }
        }
        return result
    }

    private suspend fun applyPass(request: SwitchRequest, profileName: String, state: PassState) {
        val targetCount = state.targetByKey.size

        // PHASE B — close extras ONE AT A TIME. The platform never tears down frames in parallel;
        // neither do we. No per-close timeout: the public close runs synchronously on the EDT, so a
        // coroutine timeout could not preempt it — it would only detach the engine from a
        // still-running close (or a veto modal the user is answering) and race frame disposal.
        val extrasToClose = (state.pendingCloseKeys.mapNotNull { state.openByKey[it] } + state.pendingNullExtras)
            .distinct()
            .filter { it != state.primary && !it.isDisposed }
        for (project in extrasToClose) {
            if (!isCurrent(request)) return
            val key = dependencies.windows.keyOf(project)
            when (dependencies.windows.close(project)) {
                CloseOutcome.Closed -> key?.let { state.openByKey.remove(it) }
                CloseOutcome.Refused -> {
                    if (key != null) state.refusedCloseKeys.add(key) else state.refusedNullKey.add(project)
                    log.warn("Profiles: close refused for ${project.name}; not retrying this switch")
                }
            }
            state.progress.closing -= 1
            publishSwitching(request, profileName, targetCount, state.progress)
        }

        // PHASE C — open remaining targets ONE AT A TIME. The gateway awaits each open's frame settle
        // before returning, so frames/tabs are constructed sequentially (fixes the meshed-toolbar bug).
        // The pass ledger replaces per-open ground-truth rescans; the gateway still dedups internally
        // against a project the user opened mid-pass.
        for (key in state.plan.toOpenKeys) {
            if (key == state.primaryKey || key in state.openByKey) continue
            if (!isCurrent(request)) return
            val path = state.targetByKey[key] ?: continue
            val opened = dependencies.windows.openInOwnFrame(path, key)
            if (opened != null && !opened.isDisposed) {
                state.openByKey[key] = opened
                state.progress.opened += 1
                publishSwitching(request, profileName, targetCount, state.progress)
            }
        }

        // PHASE D — settle focus on the primary once.
        if (!state.primary.isDisposed) dependencies.windows.focus(state.primary)
    }

    private fun convergenceResult(targetKeys: List<String>, targetByKey: Map<String, Path>): ConvergenceResult {
        val openByKey = dependencies.windows.openByKey()
        val stillMissing = targetKeys.filter { it !in openByKey }
        val stillExtra = openByKey.keys.filter { it !in targetByKey } +
            dependencies.windows.liveProjects().filter { dependencies.windows.keyOf(it) == null }.map { it.name }
        return ConvergenceResult(stillMissing, stillExtra)
    }

    private fun publishSwitching(request: SwitchRequest, profileName: String, targetCount: Int, progress: PassProgress) {
        if (!isCurrent(request)) return
        publishStatus(SwitchStatus.Switching(profileName, progress.opened, targetCount, progress.closing))
    }

    private fun commitActive(profileName: String) {
        if (dependencies.store.hasProfile(profileName)) {
            dependencies.store.activeProfileName = profileName
        }
        publishStatus(SwitchStatus.Idle(dependencies.store.activeProfileName))
    }

    private suspend fun publishFailureThenIdle(
        request: SwitchRequest,
        profileName: String,
        missingCount: Int,
        extraCount: Int,
    ) {
        if (!isCurrent(request)) return
        publishStatus(SwitchStatus.Failed(profileName, missingCount, extraCount))
        yield()
        if (isCurrent(request)) publishStatus(SwitchStatus.Idle(dependencies.store.activeProfileName))
    }

    private fun publishStatus(status: SwitchStatus) {
        _status.value = status
    }

    private fun isCurrent(request: SwitchRequest): Boolean {
        return desired.value?.gen == request.gen
    }

    private fun notifyMissing(profileName: String, missing: List<String>) {
        notify(
            "Profile \"$profileName\": ${missing.size} project(s) skipped (path missing):\n" + missing.joinToString("\n"),
            NotificationType.WARNING,
        )
    }

    private fun notify(content: String, type: NotificationType) = dependencies.notify(content, type)

    /** Progress counters for one pass, maintained incrementally instead of re-scanning per operation. */
    private class PassProgress(var opened: Int, var closing: Int)

    /** Everything one pass's apply step works from — derived from the pass's single scan. */
    private class PassState(
        val targetByKey: LinkedHashMap<String, Path>,
        val primaryKey: String,
        val primary: ProjectWindowHandle,
        val openByKey: LinkedHashMap<String, ProjectWindowHandle>,
        val plan: ReconcilePlan,
        val pendingCloseKeys: List<String>,
        val pendingNullExtras: List<ProjectWindowHandle>,
        val refusedCloseKeys: MutableSet<String>,
        val refusedNullKey: MutableSet<ProjectWindowHandle>,
        val progress: PassProgress,
    )

    private data class ConvergenceResult(val missingKeys: List<String>, val extraNames: List<String>) {
        val converged: Boolean get() = missingKeys.isEmpty() && extraNames.isEmpty()
    }

    companion object {
        private const val MAX_PASSES = 3

        @JvmStatic
        fun getInstance(): ProfileSwitchEngine = service()
    }
}
