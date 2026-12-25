package com.skydive.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.util.Base64
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class BackgroundAgentService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val brain = GeminiBrain()
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    companion object {
        const val CHANNEL_ID = "skydive_bg_channel"
        const val NOTIF_ID_RUNNING = 1001
        const val NOTIF_ID_DONE = 1002
        const val ACTION_LOG = "com.skydive.agent.BG_LOG"
        const val EXTRA_TEXT = "text"

        fun startTask(
            context: Context,
            apiKey: String,
            model: String,
            goal: String,
            githubToken: String
        ) {
            val intent = Intent(context, BackgroundAgentService::class.java).apply {
                putExtra("apiKey", apiKey)
                putExtra("model", model)
                putExtra("goal", goal)
                putExtra("githubToken", githubToken)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val apiKey = intent?.getStringExtra("apiKey").orEmpty()
        val model = intent?.getStringExtra("model").orEmpty().ifBlank { "gemini-helium" }
        val goal = intent?.getStringExtra("goal").orEmpty()
        val githubToken = intent?.getStringExtra("githubToken").orEmpty()

        startForeground(
            NOTIF_ID_RUNNING,
            buildNotification("Skydive AI working in background", goal.take(80), ongoing = true)
        )

        scope.launch {
            try {
                emitLog("[Background] Running: \"$goal\"")
                val result = brain.runBackgroundTask(apiKey, model, goal)
                val details = StringBuilder(result.summary)

                if (result.websiteHtml != null) {
                    val folderName = result.repoName ?: "skydive-site-${System.currentTimeMillis() / 1000}"
                    val outDir = File(getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), folderName)
                    outDir.mkdirs()
                    val indexFile = File(outDir, "index.html")
                    indexFile.writeText(result.websiteHtml)
                    details.append("\n\nSaved website: ${indexFile.absolutePath}")

                    var adminFile: File? = null
                    if (result.adminHtml != null) {
                        adminFile = File(outDir, "admin.html")
                        adminFile.writeText(result.adminHtml)
                        details.append("\nSaved admin panel: ${adminFile.absolutePath}")
                    }

                    if (githubToken.isNotBlank()) {
                        emitLog("[Background] Publishing to GitHub Pages...")
                        val liveUrl = publishToGitHubPages(
                            token = githubToken.trim(),
                            repoName = folderName,
                            indexHtml = result.websiteHtml,
                            adminHtml = result.adminHtml
                        )
                        details.append("\n\nPublished Live URL: $liveUrl")
                        if (adminFile != null) {
                            details.append("\nAdmin Panel URL: ${liveUrl}admin.html")
                        }
                    } else {
                        details.append("\n(Tip: Add a GitHub Token in Brain & Settings to auto-publish free to GitHub Pages!)")
                    }
                }

                val finalMsg = details.toString()
                emitLog("[Background DONE]\n$finalMsg")
                showDoneNotification("Skydive AI finished", result.summary)
            } catch (e: Exception) {
                val err = "Background error: ${e.message}"
                emitLog(err)
                showDoneNotification("Skydive AI error", e.message ?: "Failed")
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    private fun publishToGitHubPages(
        token: String,
        repoName: String,
        indexHtml: String,
        adminHtml: String?
    ): String {
        val jsonType = "application/json; charset=utf-8".toMediaType()

        // 1. Get GitHub username
        val userReq = Request.Builder()
            .url("https://api.github.com/user")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "application/vnd.github+json")
            .build()
        val login = http.newCall(userReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("GitHub auth failed (${resp.code})")
            JSONObject(body).getString("login")
        }

        // 2. Create public repo
        val createRepoPayload = JSONObject().apply {
            put("name", repoName)
            put("private", false)
            put("auto_init", false)
        }
        val createReq = Request.Builder()
            .url("https://api.github.com/user/repos")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "application/vnd.github+json")
            .post(createRepoPayload.toString().toRequestBody(jsonType))
            .build()
        http.newCall(createReq).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 422) {
                throw IllegalStateException("GitHub repo create failed (${resp.code})")
            }
        }

        // 3. Upload index.html and optional admin.html
        uploadFileToRepo(token, login, repoName, "index.html", indexHtml)
        if (adminHtml != null) {
            uploadFileToRepo(token, login, repoName, "admin.html", adminHtml)
        }

        // 4. Enable GitHub Pages on main branch
        val pagesPayload = JSONObject().apply {
            put("source", JSONObject().apply {
                put("branch", "main")
                put("path", "/")
            })
        }
        val pagesReq = Request.Builder()
            .url("https://api.github.com/repos/$login/$repoName/pages")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "application/vnd.github+json")
            .post(pagesPayload.toString().toRequestBody(jsonType))
            .build()
        http.newCall(pagesReq).execute().close()

        return "https://$login.github.io/$repoName/"
    }

    private fun uploadFileToRepo(
        token: String,
        owner: String,
        repo: String,
        path: String,
        content: String
    ) {
        val b64 = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("message", "Add $path via Skydive AI")
            put("content", b64)
        }
        val req = Request.Builder()
            .url("https://api.github.com/repos/$owner/$repo/contents/$path")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "application/vnd.github+json")
            .put(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Upload $path failed (${resp.code})")
            }
        }
    }

    private fun emitLog(msg: String) {
        sendBroadcast(Intent(ACTION_LOG).apply {
            setPackage(packageName)
            putExtra(EXTRA_TEXT, msg)
        })
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Skydive AI Background Tasks",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String, ongoing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(ongoing)
            .setContentIntent(openIntent)
            .build()
    }

    private fun showDoneNotification(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID_DONE, buildNotification(title, text, ongoing = false))
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
