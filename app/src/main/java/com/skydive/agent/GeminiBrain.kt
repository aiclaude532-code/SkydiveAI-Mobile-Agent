package com.skydive.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AgentAction(
    val thought: String,
    val action: String,
    val nodeId: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val endX: Int? = null,
    val endY: Int? = null,
    val text: String? = null,
    val packageName: String? = null,
    val isSensitive: Boolean = false,
    val reason: String? = null
)

data class BrainResponse(
    val interactionId: String?,
    val agentAction: AgentAction
)

class GeminiBrain {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val systemPrompt = """
        You are Skydive AI, an autonomous Android mobile-control assistant.
        You receive the user's goal, the current foreground app package, and a numbered list of interactive/visible UI elements on the screen.
        Each element has: id, text, contentDescription, className, clickable, editable, and center coordinates (cx, cy).

        Choose the SINGLE best next action to accomplish the user's goal.
        Available actions:
        - "tap_node": Tap an element by its `nodeId`. Prefer this when `nodeId` is known.
        - "tap_xy": Tap exact screen coordinates (`x`, `y`).
        - "type_text": Type `text` into an editable field (`nodeId` optional; if provided, focuses/sets text on that node).
        - "swipe": Swipe from (`x`, `y`) to (`endX`, `endY`), e.g. to scroll down/up.
        - "open_app": Launch an app by `packageName` (or app name if package is unknown).
        - "back": Press the Android Back button.
        - "home": Press the Android Home button.
        - "wait": Wait 1.5 seconds for loading/animation.
        - "done": The user's goal is completely finished. Put a short summary in `text`.

        Set `isSensitive = true` and explain in `reason` if the action would send a message/email, make a payment/purchase, delete data, or change security settings.
        Always respond with valid JSON matching the schema.
    """.trimIndent()

    private val responseSchema = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("thought", JSONObject().put("type", "string"))
            put("action", JSONObject().apply {
                put("type", "string")
                put("enum", JSONArray(listOf(
                    "tap_node", "tap_xy", "type_text", "swipe",
                    "open_app", "back", "home", "wait", "done"
                )))
            })
            put("nodeId", JSONObject().put("type", "integer"))
            put("x", JSONObject().put("type", "integer"))
            put("y", JSONObject().put("type", "integer"))
            put("endX", JSONObject().put("type", "integer"))
            put("endY", JSONObject().put("type", "integer"))
            put("text", JSONObject().put("type", "string"))
            put("packageName", JSONObject().put("type", "string"))
            put("isSensitive", JSONObject().put("type", "boolean"))
            put("reason", JSONObject().put("type", "string"))
        })
        put("required", JSONArray(listOf("thought", "action", "isSensitive")))
    }

    suspend fun decideNextAction(
        apiKey: String,
        model: String,
        userGoal: String,
        currentPackage: String,
        screenElementsSummary: String,
        stepNumber: Int,
        previousInteractionId: String?
    ): BrainResponse = withContext(Dispatchers.IO) {
        val userMessage = buildString {
            appendLine("Goal: $userGoal")
            appendLine("Step: $stepNumber")
            appendLine("Current App Package: $currentPackage")
            appendLine("Screen Elements:")
            appendLine(screenElementsSummary)
        }

        val payload = JSONObject().apply {
            put("model", model.ifBlank { "gemini-helium" })
            put("system_instruction", systemPrompt)
            put("input", userMessage)
            if (!previousInteractionId.isNullOrBlank()) {
                put("previous_interaction_id", previousInteractionId)
            }
            put("response_format", JSONObject().apply {
                put("type", "text")
                put("mime_type", "application/json")
                put("schema", responseSchema)
            })
        }

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1/interactions")
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { response ->
            val bodyString = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Gemini API error (${response.code}): $bodyString")
            }

            val root = JSONObject(bodyString)
            val interactionId = root.optString("id").takeIf { it.isNotBlank() }
            val outputText = extractModelOutputText(root)
                ?: throw IllegalStateException("Empty model output from Gemini Interactions API.")

            val actionJson = JSONObject(outputText)
            val parsedAction = AgentAction(
                thought = actionJson.optString("thought", ""),
                action = actionJson.optString("action", "wait"),
                nodeId = if (actionJson.has("nodeId") && !actionJson.isNull("nodeId")) actionJson.getInt("nodeId") else null,
                x = if (actionJson.has("x") && !actionJson.isNull("x")) actionJson.getInt("x") else null,
                y = if (actionJson.has("y") && !actionJson.isNull("y")) actionJson.getInt("y") else null,
                endX = if (actionJson.has("endX") && !actionJson.isNull("endX")) actionJson.getInt("endX") else null,
                endY = if (actionJson.has("endY") && !actionJson.isNull("endY")) actionJson.getInt("endY") else null,
                text = actionJson.optString("text").takeIf { it.isNotBlank() },
                packageName = actionJson.optString("packageName").takeIf { it.isNotBlank() },
                isSensitive = actionJson.optBoolean("isSensitive", false),
                reason = actionJson.optString("reason").takeIf { it.isNotBlank() }
            )

            BrainResponse(interactionId = interactionId, agentAction = parsedAction)
        }
    }

    private fun extractModelOutputText(root: JSONObject): String? {
        val steps = root.optJSONArray("steps") ?: return null
        val textParts = mutableListOf<String>()
        for (i in steps.length() - 1 downTo 0) {
            val step = steps.optJSONObject(i) ?: continue
            if (step.optString("type") == "model_output") {
                val content = step.optJSONArray("content") ?: continue
                for (j in 0 until content.length()) {
                    val item = content.optJSONObject(j) ?: continue
                    if (item.optString("type") == "text") {
                        val t = item.optString("text")
                        if (t.isNotBlank()) textParts.add(t)
                    }
                }
                if (textParts.isNotEmpty()) break
            }
        }
        return if (textParts.isEmpty()) null else textParts.joinToString("")
    }
}
