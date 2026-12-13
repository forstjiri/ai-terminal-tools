// Turn state machine — tracks each turn's AI file changes by terminal tab and upstream session
package io.github.q110.aiterminaltools.monitor

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import io.github.q110.aiterminaltools.settings.AiTerminalToolsSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Service(Service.Level.PROJECT)
class AiTurnMonitorService(
    private val project: Project
) {
    private val log = Logger.getInstance(AiTurnMonitorService::class.java)

    private val tabs = ConcurrentHashMap<String, AiTerminalTabContext>()
    private val turns = ConcurrentHashMap<String, AiTurnState>()

    /**
     * Baseline walks and end-of-turn scans read the whole project; run them off the event
     * thread so before_write events (and therefore the AI tool's next edit) are not blocked
     * by the walk. Single thread keeps per-tab ordering (baseline before its turn's scan).
     */
    private val scanExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ai-terminal-tools-turn-scan").apply { isDaemon = true }
    }

    /** Register an AI terminal started by the plugin; subsequent HTTP events must match tabId/token */
    fun registerTab(context: AiTerminalTabContext) {
        tabs[context.tabId] = context
        if (context.tool == AiTool.OPENCODE_V2) rewriteOpenCodeV2Bridge()
        if (context.tool == AiTool.CODEX) {
            startTurn(context, AiTurnEvent(context.tool, AiTurnEventType.TURN_START, context.tabId, context.token, null, emptyList(), ""))
        }
        log.info("Registered AI terminal tab: ${context.tabId} (${context.tool})")
    }

    fun unregisterTab(tabId: String) {
        val removed = tabs.remove(tabId)
        if (removed?.tool == AiTool.OPENCODE_V2) rewriteOpenCodeV2Bridge()
        for (key in turns.filterValues { it.tabId == tabId }.keys) {
            val turn = turns.remove(key) ?: continue
            if (turn.changedFiles.isNotEmpty()) {
                log.info("Tab $tabId unregistered with ${turn.changedFiles.size} uncommitted changes, finishing turn")
                submitTurnTask {
                    refreshAndShowDiff(turn)
                }
            }
        }
    }

    /** Run scan-heavy turn work on the background executor; never block the event thread. */
    private fun submitTurnTask(task: () -> Unit) {
        scanExecutor.execute {
            try {
                if (!project.isDisposed) task()
            } catch (throwable: Throwable) {
                log.warn("Turn task failed: ${throwable.message}")
            }
        }
    }

    /**
     * Rewrite the OpenCode V2 bridge file for every working directory that still has
     * OpenCode 2 tabs. The generated JS plugin runs inside the shared background
     * server and reads its event-server target from this file (see AiTurnOpenCodeV2Bridge).
     */
    private fun rewriteOpenCodeV2Bridge() {
        try {
            val port = project.service<AiTurnEventServer>().ensureStarted()
            val byDirectory = tabs.values
                .filter { it.tool == AiTool.OPENCODE_V2 }
                .groupBy { it.workingDirectory }
            for ((directory, contexts) in byDirectory) {
                val ordered = contexts.sortedBy { it.createdAtMillis }.map { it.tabId to it.token }
                AiTurnOpenCodeV2Bridge.write(directory, port, ordered)
            }
        } catch (throwable: Throwable) {
            log.warn("Failed to rewrite OpenCode V2 bridge file: ${throwable.message}")
        }
    }

    /** Allow a later VFS fallback listener to read the active turns */
    fun activeTurns(): List<AiTurnState> {
        return turns.values.toList()
    }

    /** Handle normalized events sent by Claude hooks / the OpenCode plugin */
    fun handle(event: AiTurnEvent) {
        val tab = tabs[event.tabId]
        if (tab == null) {
            log.warn("Received event for unknown tabId: ${event.tabId}")
            return
        }

        if (!tab.accepts(event)) {
            log.warn("Token mismatch for tabId: ${event.tabId}")
            return
        }

        log.debug("Event ${event.type} for tab ${event.tabId}, paths=${event.paths.size}, session=${event.sessionId}")

        when (event.type) {
            AiTurnEventType.TURN_START -> startTurn(tab, event)
            AiTurnEventType.BEFORE_WRITE -> beforeWrite(tab, event)
            AiTurnEventType.FILE_CHANGED -> fileChanged(tab, event)
            AiTurnEventType.TURN_END -> finishTurn(tab, event, failed = false)
            AiTurnEventType.TURN_END_FAILED -> finishTurn(tab, event, failed = true)
        }
    }

    /**
     * One OpenCode 2 tab can run several sessions at once, so each session gets its own turn;
     * otherwise their edits and turn boundaries would be mixed in a single per-tab turn.
     */
    private fun turnKey(tab: AiTerminalTabContext, event: AiTurnEvent): String {
        val sessionId = event.sessionId
        return if (tab.tool == AiTool.OPENCODE_V2 && !sessionId.isNullOrBlank()) "${tab.tabId}#$sessionId" else tab.tabId
    }

    private fun startTurn(tab: AiTerminalTabContext, event: AiTurnEvent) {
        val key = turnKey(tab, event)
        val existing = turns[key]
        if (existing != null) {
            if (isOpenCodeTool(tab.tool) && attachOpenCodeSessionIfMissing(tab, existing, event)) {
                return
            }

            // The same OpenCode session may send busy repeatedly; do not end the current turn early.
            if (isSameKnownOpenCodeSession(tab, existing, event)) {
                log.debug("Duplicate turn_start for OpenCode tab ${tab.tabId}, turn ${existing.turnId} continues")
                return
            }

            // Claude normally ends with Stop; finish the previous turn if a new one starts first.
            log.info("Previous turn ${existing.turnId} for tab ${tab.tabId} not finished, auto-finishing")
            turns.remove(key, existing)
            submitTurnTask {
                collectScanDetectedChanges(existing)
                runOnTurnEndCommand(existing)
                if (existing.changedFiles.isNotEmpty()) {
                    refreshAndShowDiff(existing)
                }
            }
        }

        val turnId = UUID.randomUUID().toString()
        turns[key] = AiTurnState(
            turnId = turnId,
            tabId = tab.tabId,
            tool = tab.tool,
            startedAtMillis = System.currentTimeMillis(),
            cwd = tab.workingDirectory,
            upstreamSessionId = event.sessionId
        )
        submitTurnTask {
            captureBaselineIfNeeded(turns[key])
        }
        log.info("Started turn $turnId for tab ${tab.tabId}, session=${event.sessionId}")
    }

    private fun beforeWrite(tab: AiTerminalTabContext, event: AiTurnEvent) {
        val turn = turnForWriteEvent(tab, event) ?: return
        turn.writeEventsSeen = true
        captureSnapshots(turn, event.paths)
    }

    private fun fileChanged(tab: AiTerminalTabContext, event: AiTurnEvent) {
        val turn = turnForWriteEvent(tab, event) ?: return
        turn.writeEventsSeen = true
        markChangedPaths(turn, event)
    }

    private fun turnForWriteEvent(tab: AiTerminalTabContext, event: AiTurnEvent): AiTurnState? {
        val key = turnKey(tab, event)
        val existing = turns[key]
        if (existing == null) {
            log.debug("${event.type} received but no active turn for tab ${tab.tabId}, auto-starting turn")
            startTurn(tab, event)
            return turns[key]
        }

        if (isDifferentKnownOpenCodeSession(tab, existing, event)) {
            // Late file events from an old session must not contaminate the current session's Diff.
            log.debug(
                "Ignoring ${event.type} for OpenCode session ${event.sessionId}; " +
                    "active turn ${existing.turnId} belongs to ${existing.upstreamSessionId}"
            )
            return null
        }

        if (isOpenCodeTool(tab.tool) && attachOpenCodeSessionIfMissing(tab, existing, event)) {
            return turns[key]
        }

        return existing
    }

    private fun attachOpenCodeSessionIfMissing(
        tab: AiTerminalTabContext,
        turn: AiTurnState,
        event: AiTurnEvent
    ): Boolean {
        if (!isOpenCodeTool(tab.tool)) return false
        val eventSessionId = event.sessionId
        if (turn.upstreamSessionId.isNullOrBlank() && !eventSessionId.isNullOrBlank()) {
            // file_changed/before_write may arrive before busy; use the write event to fill in sessionID.
            turns[turnKey(tab, event)] = turn.copy(upstreamSessionId = eventSessionId)
            log.debug("Attached OpenCode session $eventSessionId to turn ${turn.turnId}")
            return true
        }
        return false
    }

    private fun isSameKnownOpenCodeSession(
        tab: AiTerminalTabContext,
        turn: AiTurnState,
        event: AiTurnEvent
    ): Boolean {
        return isOpenCodeTool(tab.tool) &&
            !turn.upstreamSessionId.isNullOrBlank() &&
            turn.upstreamSessionId == event.sessionId
    }

    private fun isDifferentKnownOpenCodeSession(
        tab: AiTerminalTabContext,
        turn: AiTurnState,
        event: AiTurnEvent
    ): Boolean {
        return isOpenCodeTool(tab.tool) &&
            !turn.upstreamSessionId.isNullOrBlank() &&
            !event.sessionId.isNullOrBlank() &&
            turn.upstreamSessionId != event.sessionId
    }

    private fun markChangedPaths(turn: AiTurnState, event: AiTurnEvent) {
        // Use event paths when available; otherwise fall back to paths with snapshots saved this turn.
        val paths = if (event.paths.isNotEmpty()) {
            event.paths.mapNotNull { normalizePath(turn.cwd, it) }
        } else {
            turn.beforeSnapshots.keys.toList()
        }

        val missingSnapshots = paths.filter { it !in turn.beforeSnapshots }
        if (missingSnapshots.isNotEmpty()) {
            log.warn(
                "file_changed for ${missingSnapshots.size} path(s) without before_snapshot: " +
                    missingSnapshots.joinToString { it.fileName?.toString() ?: it.toString() }
            )
        }

        for (path in paths) {
            turn.changedFiles.add(path)
        }
    }

    private fun finishTurn(tab: AiTerminalTabContext, event: AiTurnEvent, failed: Boolean) {
        val key = turnKey(tab, event)
        val turn = turns[key]
        if (turn == null) {
            log.debug("turn_end received but no active turn for tab ${tab.tabId}")
            return
        }

        if (isOpenCodeTool(tab.tool) && !canFinishOpenCodeTurn(turn, event)) {
            // A late session.idle must not end an active turn from a later session.
            log.debug(
                "Ignoring turn_end for OpenCode session ${event.sessionId}; " +
                    "active turn ${turn.turnId} belongs to ${turn.upstreamSessionId}"
            )
            return
        }

        if (!turns.remove(key, turn)) {
            log.debug("Turn ${turn.turnId} was already finished for tab ${tab.tabId}")
            return
        }

        log.info(
            "Finishing turn ${turn.turnId} for tab ${tab.tabId}, " +
                "changed files: ${turn.changedFiles.size}, failed: $failed"
        )

        submitTurnTask {
            collectScanDetectedChanges(turn)
            runOnTurnEndCommand(turn)
            if (turn.changedFiles.isNotEmpty()) {
                refreshAndShowDiff(turn)
            }
        }

        if (tab.tool == AiTool.CODEX && !project.isDisposed) {
            startTurn(tab, event)
        }
    }

    /**
     * Diff the project against the turn's baseline for scan-based strategies.
     * WRITE_EVENTS_OR_SCAN_FALLBACK scans only when no write event arrived,
     * so unrelated edits made while the turn ran are not reported.
     */
    private fun collectScanDetectedChanges(turn: AiTurnState) {
        val snapshotService = project.service<AiTurnSnapshotService>()
        when (turn.tool.changeDetection) {
            AiChangeDetectionStrategy.ALWAYS_SCAN ->
                turn.changedFiles.addAll(snapshotService.changedGitTrackedProjectFiles(turn, turn.cwd))
            AiChangeDetectionStrategy.WRITE_EVENTS_OR_SCAN_FALLBACK ->
                if (!turn.writeEventsSeen) {
                    // No write-tool event arrived this turn; diff the whole project against the baseline.
                    val scanned = snapshotService.changedProjectFiles(turn, turn.cwd)
                    log.info(
                        "Fallback scan for turn ${turn.turnId}: ${scanned.size} changed file(s) " +
                            "(no write events received)"
                    )
                    // Files already claimed by other concurrent turns (other sessions) are not ours.
                    val claimed = turns.values.filter { it !== turn }.flatMap { it.changedFiles }.toSet()
                    turn.changedFiles.addAll(scanned.filter { it !in claimed })
                }
            AiChangeDetectionStrategy.WRITE_EVENTS -> Unit
        }
    }

    /** Capture a project baseline for strategies that may fall back to a scan. */
    private fun captureBaselineIfNeeded(turn: AiTurnState?) {
        if (turn == null) return
        when (turn.tool.changeDetection) {
            AiChangeDetectionStrategy.ALWAYS_SCAN ->
                project.service<AiTurnSnapshotService>().captureGitTrackedProjectBefore(turn, turn.cwd)
            AiChangeDetectionStrategy.WRITE_EVENTS_OR_SCAN_FALLBACK ->
                project.service<AiTurnSnapshotService>().captureProjectBefore(turn, turn.cwd)
            AiChangeDetectionStrategy.WRITE_EVENTS -> Unit
        }
    }

    private fun canFinishOpenCodeTurn(turn: AiTurnState, event: AiTurnEvent): Boolean {
        val eventSessionId = event.sessionId
        if (eventSessionId.isNullOrBlank()) {
            log.warn("OpenCode turn_end without sessionID ignored for turn ${turn.turnId}")
            return false
        }

        val turnSessionId = turn.upstreamSessionId
        return turnSessionId.isNullOrBlank() || turnSessionId == eventSessionId
    }

    private fun isOpenCodeTool(tool: AiTool): Boolean {
        return tool == AiTool.OPENCODE || tool == AiTool.OPENCODE_V2
    }

    private fun captureSnapshots(turn: AiTurnState, rawPaths: List<String>) {
        val snapshotService = project.service<AiTurnSnapshotService>()
        val paths = rawPaths.mapNotNull { normalizePath(turn.cwd, it) }
        for (path in paths) {
            snapshotService.captureBeforeIfAbsent(turn, path)
        }
    }

    private fun refreshAndShowDiff(turn: AiTurnState) {
        try {
            // Refresh VFS after external CLI changes so the Diff reads the latest contents.
            val files = turn.changedFiles.map { it.toFile() }
            LocalFileSystem.getInstance().refreshIoFiles(files, false, true, null)
        } catch (exception: Throwable) {
            log.warn("Failed to refresh files", exception)
        }

        project.service<AiTurnDiffPresenter>().showDiff(turn)
    }

    internal fun normalizePath(cwd: Path, raw: String): Path? {
        val cleaned = raw.trim()
            .removePrefix("@")

        if (cleaned.isBlank()) return null

        val cleanedPath = cleaned.replace('\\', '/')

        val path = try {
            Path.of(cleanedPath)
        } catch (_: Throwable) {
            return null
        }

        val absolute = if (path.isAbsolute) path else cwd.resolve(path)
        val normalized = absolute.normalize()

        // Events may reference only project files, preventing local HTTP events from reading outside the project.
        val projectBase = project.basePath?.let { Path.of(it).normalize() } ?: return null
        if (!normalized.startsWith(projectBase)) {
            log.debug("Path $normalized is outside project base $projectBase, ignoring")
            return null
        }

        val relativePath = projectBase.relativize(normalized).toString()
        if (relativePath.isEmpty()) {
            log.debug("Path $normalized is project base, skipping")
            return null
        }

        if (Files.isDirectory(normalized)) {
            log.debug("Path $normalized is a directory, skipping")
            return null
        }

        for (ignored in IGNORED_DIRECTORIES) {
            if (relativePath.startsWith("$ignored/") || relativePath.startsWith("$ignored${File.separator}")) {
                log.debug("Path $normalized is in ignored directory $ignored, skipping")
                return null
            }
        }

        return normalized
    }

    private fun runOnTurnEndCommand(turn: AiTurnState) {
        val raw = AiTerminalToolsSettings.getInstance().getState().onTurnEndCommand.trim()
        if (raw.isEmpty()) return

        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val shellCommand = if (isWindows) listOf("cmd", "/c", raw) else listOf("sh", "-c", raw)
        val cwd = project.basePath?.let { Path.of(it) }

        Thread {
            try {
                val process = ProcessBuilder(shellCommand)
                    .apply {
                        directory(cwd?.toFile())
                        environment()["AITT_TAB_ID"] = turn.tabId
                        environment()["AITT_TOOL"] = turn.tool.name
                    }
                    .redirectErrorStream(true)
                    .start()
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    log.warn("On-turn-end command timed out after 30s: $raw")
                    process.destroyForcibly()
                }
            } catch (e: Exception) {
                log.warn("On-turn-end command failed: $raw", e)
            }
        }.also { it.isDaemon = true }.start()
    }

    companion object {
        private val IGNORED_DIRECTORIES = setOf(
            ".git", "node_modules", "target", "build", "dist", ".idea"
        )
    }
}
