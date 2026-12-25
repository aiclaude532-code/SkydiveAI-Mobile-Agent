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
    val agentAction: AgentAction
)

data class BackgroundTaskResult(
    val summary: String,
    val websiteHtml: String? = null,
    val adminHtml: String? = null,
    val repoName: String? = null
)

class GeminiBrain {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val screenSystemPrompt = """
        You are Skydive AI, an Android mobile-control assistant.
        You receive the user's goal, the current foreground app package, previous steps taken, and a numbered list of visible UI elements on the screen.
        Choose the SINGLE best next action:
        - "tap_node": Tap an element by its `nodeId`.
        - "tap_xy": Tap exact screen coordinates (`x`, `y`).
        - "type_text": Type `text` into an editable field (`nodeId` optional).
        - "swipe": Swipe from (`x`, `y`) to (`endX`, `endY`).
        - "open_app": Launch an app by `packageName` or app name.
        - "back": Press Android Back.
        - "home": Press Android Home.
        - "wait": Wait 1.5 seconds.
        - "done": Goal is complete; put a short summary in `text`.
        Set `isSensitive = true` if the action sends a message/email, makes a payment, deletes data, or changes security settings.
        Always respond with valid JSON matching the schema.
    """.trimIndent()

    private val screenResponseSchema = JSONObject().apply {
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
        historySummary: String
    ): BrainResponse = withContext(Dispatchers.IO) {
        val userMessage = buildString {
            appendLine("Goal: $userGoal")
            appendLine("Step: $stepNumber")
            appendLine("Current App Package: $currentPackage")
            if (historySummary.isNotBlank()) {
                appendLine("Previous Actions:")
                appendLine(historySummary)
            }
            appendLine("Screen Elements:")
            appendLine(screenElementsSummary.take(6000))
        }

        val payload = JSONObject().apply {
            put("model", model.ifBlank { "gemini-helium" })
            put("system_instruction", screenSystemPrompt)
            put("input", userMessage)
            put("store", false)
            put("response_format", JSONObject().apply {
                put("type", "text")
                put("mime_type", "application/json")
                put("schema", screenResponseSchema)
            })
        }

        val root = postInteraction(apiKey, payload)
        val outputText = extractModelOutputText(root)
            ?: throw IllegalStateException("Empty model output from Gemini API.")

        val cleanJson = stripMarkdownFences(outputText)
        val actionJson = JSONObject(cleanJson)
        val parsedAction = AgentAction(
            thought = actionJson.optString("thought", ""),
            action = actionJson.optString("action", "wait"),
            nodeId = actionJson.optNullableInt("nodeId"),
            x = actionJson.optNullableInt("x"),
            y = actionJson.optNullableInt("y"),
            endX = actionJson.optNullableInt("endX"),
            endY = actionJson.optNullableInt("endY"),
            text = actionJson.optString("text").takeIf { it.isNotBlank() && it != "null" },
            packageName = actionJson.optString("packageName").takeIf { it.isNotBlank() && it != "null" },
            isSensitive = actionJson.optBoolean("isSensitive", false),
            reason = actionJson.optString("reason").takeIf { it.isNotBlank() && it != "null" }
        )

        BrainResponse(agentAction = parsedAction)
    }

    suspend fun runBackgroundTask(
        apiKey: String,
        model: String,
        userGoal: String
    ): BackgroundTaskResult = withContext(Dispatchers.IO) {
        val bgSystemPrompt = """
            You are Skydive AI running in silent background mode on Android.
            You have Google Search and URL Context tools to look up live information (like YouTube channel stats, subscriber counts, news, prices, etc.).
            If the user asks to create a website (and/or admin panel), generate complete, self-contained, modern, responsive HTML/CSS/JS code.
            Return ONLY valid JSON with these fields:
            {
              "summary": "Clear answer or status for the user",
              "repoName": "short-kebab-case-name-if-website",
              "websiteHtml": "Full <!DOCTYPE html>... code for index.html if creating a website, otherwise null",
              "adminHtml": "Full <!DOCTYPE html>... code for admin.html (with login/edit controls using localStorage or GitHub API) if requested, otherwise null"
            }
        """.trimIndent()

        val payload = JSONObject().apply {
            put("model", model.ifBlank { "gemini-helium" })
            put("system_instruction", bgSystemPrompt)
            put("input", userGoal)
            put("store", false)
            put("tools", JSONArray().apply {
                put(JSONObject().put("type", "google_search"))
                put(JSONObject().put("type", "url_context"))
            })
        }

        val root = postInteraction(apiKey, payload)
        val outputText = extractModelOutputText(root)
            ?: throw IllegalStateException("Empty response from Gemini background task.")

        val clean = stripMarkdownFences(outputText)
        return@withContext try {
            val obj = JSONObject(clean)
            BackgroundTaskResult(
                summary = obj.optString("summary", clean),
                websiteHtml = obj.optString("websiteHtml").takeIf { it.isNotBlank() && it != "null" },
                adminHtml = obj.optString("adminHtml").takeIf { it.isNotBlank() && it != "null" },
                repoName = obj.optString("repoName").takeIf { it.isNotBlank() && it != "null" }
            )
        } catch (_: Exception) {
            BackgroundTaskResult(summary = outputText)
        }
    }

    private fun postInteraction(apiKey: String, payload: JSONObject): JSONObject {
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1/interactions")
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { response ->
            val bodyString = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Gemini API (${response.code}): ${bodyString.take(300)}")
            }
            return JSONObject(bodyString)
        }
    }

    private fun stripMarkdownFences(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("```")) {
            val firstNewline = trimmed.indexOf('\n')
            val lastFence = trimmed.lastIndexOf("```")
            if (firstNewline != -1 && lastFence > firstNewline) {
                return trimmed.substring(firstNewline + 1, lastFence).trim()
            }
        }
        return trimmed
    }

    private fun JSONObject.optNullableInt(key: String): Int? {
        return if (has(key) && !isNull(key)) optInt(key) else null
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
