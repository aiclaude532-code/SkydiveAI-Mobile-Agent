package com.skydive.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AgentController(
    private val brain: GeminiBrain,
    private val onLog: (String) -> Unit,
    private val onConfirmSensitive: suspend (AgentAction) -> Boolean,
    private val onFinished: (String) -> Unit
) {
    private var runningJob: Job? = null

    fun isRunning(): Boolean = runningJob?.isActive == true

    fun start(
        scope: CoroutineScope,
        apiKey: String,
        model: String,
        goal: String,
        confirmSensitiveActions: Boolean,
        maxSteps: Int = 20
    ) {
        stop()
        runningJob = scope.launch(Dispatchers.Default) {
            val service = MobileAccessibilityService.instance
            if (service == null) {
                onLog("ERROR: Accessibility Service is not enabled.")
                onFinished("Please enable Skydive AI Mobile Control in Accessibility Settings.")
                return@launch
            }

            var previousInteractionId: String? = null
            onLog("Starting goal: \"$goal\" using $model")

            try {
                for (step in 1..maxSteps) {
                    if (!isActive) break

                    val snapshot = service.captureScreenSnapshot()
                    onLog("--- Step $step (${snapshot.packageName}) ---")

                    val response = brain.decideNextAction(
                        apiKey = apiKey,
                        model = model,
                        userGoal = goal,
                        currentPackage = snapshot.packageName,
                        screenElementsSummary = snapshot.elementsSummary,
                        stepNumber = step,
                        previousInteractionId = previousInteractionId
                    )
                    previousInteractionId = response.interactionId
                    val act = response.agentAction

                    onLog("Brain: ${act.thought}")
                    onLog("Action: ${act.action} (sensitive=${act.isSensitive})")

                    if (act.action == "done") {
                        onFinished(act.text ?: "Task completed.")
                        return@launch
                    }

                    if (confirmSensitiveActions && act.isSensitive) {
                        val allowed = onConfirmSensitive(act)
                        if (!allowed) {
                            onLog("Stopped: User declined sensitive action.")
                            onFinished("Stopped before sensitive action.")
                            return@launch
                        }
                    }

                    val ok = executeAction(service, snapshot, act)
                    onLog("Execution: ${if (ok) "OK" else "Failed"}")
                    delay(1200)
                }

                onFinished("Reached max steps ($maxSteps).")
            } catch (e: Exception) {
                onLog("ERROR: ${e.message}")
                onFinished("Error: ${e.message}")
            }
        }
    }

    fun stop() {
        runningJob?.cancel()
        runningJob = null
    }

    private suspend fun executeAction(
        service: MobileAccessibilityService,
        snapshot: ScreenSnapshot,
        act: AgentAction
    ): Boolean {
        return when (act.action) {
            "tap_node" -> {
                val node = act.nodeId?.let { snapshot.nodeMap[it] }
                if (node != null) service.clickNode(node)
                else if (act.x != null && act.y != null) service.tapCoordinates(act.x, act.y)
                else false
            }
            "tap_xy" -> {
                if (act.x != null && act.y != null) service.tapCoordinates(act.x, act.y) else false
            }
            "type_text" -> {
                val node = act.nodeId?.let { snapshot.nodeMap[it] }
                service.setTextOnNode(node, act.text.orEmpty())
            }
            "swipe" -> {
                service.swipe(
                    act.x ?: 540,
                    act.y ?: 1600,
                    act.endX ?: 540,
                    act.endY ?: 600
                )
            }
            "open_app" -> {
                val pkg = act.packageName ?: act.text ?: return false
                service.launchApp(pkg)
            }
            "back" -> service.pressBack()
            "home" -> service.pressHome()
            "wait" -> {
                delay(1500)
                true
            }
            else -> false
        }
    }
}
