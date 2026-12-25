package com.skydive.agent

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var etApiKey: TextInputEditText
    private lateinit var etGithubToken: TextInputEditText
    private lateinit var spinnerModel: Spinner
    private lateinit var tvKeyStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var switchBackgroundMode: MaterialSwitch
    private lateinit var switchConfirmSensitive: MaterialSwitch
    private lateinit var etCommand: TextInputEditText
    private lateinit var tvLog: TextView

    private val brain = GeminiBrain()
    private lateinit var controller: AgentController

    private val models = listOf(
        "gemini-helium",
        "gemini-4-neon",
        "gemini-4-hydrogen",
        "gemini-3.5-flash-lite"
    )

    private val prefs by lazy {
        getSharedPreferences("skydive_brain_prefs", MODE_PRIVATE)
    }

    private val bgLogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val msg = intent?.getStringExtra(BackgroundAgentService.EXTRA_TEXT) ?: return
            tvLog.append("$msg\n\n")
        }
    }

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                etCommand.setText(spoken)
                startAgentWithCommand(spoken)
            }
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchVoiceRecognizer()
        else Toast.makeText(this, "Microphone permission required for voice input.", Toast.LENGTH_SHORT).show()
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etApiKey = findViewById(R.id.etApiKey)
        etGithubToken = findViewById(R.id.etGithubToken)
        spinnerModel = findViewById(R.id.spinnerModel)
        tvKeyStatus = findViewById(R.id.tvKeyStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        switchBackgroundMode = findViewById(R.id.switchBackgroundMode)
        switchConfirmSensitive = findViewById(R.id.switchConfirmSensitive)
        etCommand = findViewById(R.id.etCommand)
        tvLog = findViewById(R.id.tvLog)

        spinnerModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, models)

        val savedKey = prefs.getString("gemini_api_key", "").orEmpty()
        val savedGithub = prefs.getString("github_token", "").orEmpty()
        val savedModel = prefs.getString("gemini_model", "gemini-helium").orEmpty()
        val bgMode = prefs.getBoolean("background_mode", true)
        val confirmSensitive = prefs.getBoolean("confirm_sensitive", true)

        etApiKey.setText(savedKey)
        etGithubToken.setText(savedGithub)
        switchBackgroundMode.isChecked = bgMode
        switchConfirmSensitive.isChecked = confirmSensitive
        val modelIndex = models.indexOf(savedModel).takeIf { it >= 0 } ?: 0
        spinnerModel.setSelection(modelIndex)
        updateKeyStatus(savedKey)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        controller = AgentController(
            brain = brain,
            onLog = { line ->
                runOnUiThread {
                    tvLog.append("$line\n")
                }
            },
            onConfirmSensitive = { action ->
                askUserConfirmation(action)
            },
            onFinished = { summary ->
                runOnUiThread {
                    tvLog.append("DONE: $summary\n\n")
                    Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
                }
            }
        )

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val key = etApiKey.text?.toString()?.trim().orEmpty()
            val gh = etGithubToken.text?.toString()?.trim().orEmpty()
            val model = spinnerModel.selectedItem?.toString() ?: "gemini-helium"
            prefs.edit()
                .putString("gemini_api_key", key)
                .putString("github_token", gh)
                .putString("gemini_model", model)
                .apply()
            updateKeyStatus(key)
            Toast.makeText(this, "Brain settings saved.", Toast.LENGTH_SHORT).show()
        }

        switchBackgroundMode.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("background_mode", isChecked).apply()
        }

        switchConfirmSensitive.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("confirm_sensitive", isChecked).apply()
        }

        findViewById<Button>(R.id.btnOpenAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnVoice).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                launchVoiceRecognizer()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        findViewById<Button>(R.id.btnRun).setOnClickListener {
            val cmd = etCommand.text?.toString()?.trim().orEmpty()
            if (cmd.isEmpty()) {
                Toast.makeText(this, "Enter or speak a command first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startAgentWithCommand(cmd)
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            controller.stop()
            stopService(Intent(this, BackgroundAgentService::class.java))
            tvLog.append("Stopped by user.\n")
        }

        val filter = IntentFilter(BackgroundAgentService.ACTION_LOG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bgLogReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(bgLogReceiver, filter)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(bgLogReceiver)
    }

    override fun onResume() {
        super.onResume()
        val enabled = MobileAccessibilityService.instance != null
        tvAccessibilityStatus.text = if (enabled) {
            "Accessibility Service: CONNECTED"
        } else {
            "Accessibility Service: NOT ENABLED"
        }
    }

    private fun updateKeyStatus(key: String) {
        tvKeyStatus.text = if (key.isNotBlank()) "Key saved (${key.take(6)}...)" else "No key saved"
    }

    private fun startAgentWithCommand(command: String) {
        val apiKey = prefs.getString("gemini_api_key", "").orEmpty().ifBlank {
            etApiKey.text?.toString()?.trim().orEmpty()
        }
        if (apiKey.isBlank()) {
            Toast.makeText(this, "Please paste and save your Gemini API Key first.", Toast.LENGTH_LONG).show()
            return
        }
        val githubToken = prefs.getString("github_token", "").orEmpty().ifBlank {
            etGithubToken.text?.toString()?.trim().orEmpty()
        }
        val model = spinnerModel.selectedItem?.toString() ?: "gemini-helium"
        tvLog.text = ""

        if (switchBackgroundMode.isChecked) {
            tvLog.append("Starting Silent Background Task... You can switch apps and use your phone normally.\n")
            BackgroundAgentService.startTask(
                context = this,
                apiKey = apiKey,
                model = model,
                goal = command,
                githubToken = githubToken
            )
            Toast.makeText(this, "Running in background! Check notifications for results.", Toast.LENGTH_LONG).show()
        } else {
            controller.start(
                scope = lifecycleScope,
                apiKey = apiKey,
                model = model,
                goal = command,
                confirmSensitiveActions = switchConfirmSensitive.isChecked
            )
        }
    }

    private fun launchVoiceRecognizer() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your command for Skydive AI")
        }
        voiceLauncher.launch(intent)
    }

    private suspend fun askUserConfirmation(action: AgentAction): Boolean = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<Boolean>()
        AlertDialog.Builder(this@MainActivity)
            .setTitle("Confirm Sensitive Action")
            .setMessage("Action: ${action.action}\nReason: ${action.reason ?: action.thought}\n\nAllow AI to proceed?")
            .setPositiveButton("Allow") { _, _ -> deferred.complete(true) }
            .setNegativeButton("Cancel") { _, _ -> deferred.complete(false) }
            .setCancelable(false)
            .show()
        deferred.await()
    }
}
