package com.audioactas.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.audioactas.app.databinding.ActivityMainBinding
import com.audioactas.app.databinding.DialogSettingsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: SettingsStore

    private var currentSummary: String = ""
    private var currentAudioBaseName: String = "audio"

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleSelectedAudio(uri)
        }
    }

    private val createTxtLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null && currentSummary.isNotBlank()) {
            saveSummaryToUri(uri, currentSummary)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settings = SettingsStore(this)
        updateDownloadButtonState()

        binding.btnDownloadTxt.setOnClickListener {
            if (currentSummary.isNotBlank()) {
                val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
                val safeName = currentAudioBaseName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                createTxtLauncher.launch("Resumen_${safeName}_${stamp}.txt")
            }
        }

        binding.btnSettings.setOnClickListener {
            showSettingsDialog()
        }

        binding.btnSelectAudio.setOnClickListener {
            if (!settings.isConfigured()) {
                Toast.makeText(
                    this,
                    "Primero configura tus llaves gratuitas en Ajustes.",
                    Toast.LENGTH_LONG
                ).show()
                showSettingsDialog()
                return@setOnClickListener
            }
            pickAudioLauncher.launch(arrayOf("audio/*", "video/mp4", "application/ogg"))
        }

        handleOAuthIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntent(intent)
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "audioactas" && data.host == "oauth" && data.path?.startsWith("/openrouter") == true) {
            val code = data.getQueryParameter("code")
            val verifier = settings.pendingPkceVerifier
            if (code.isNullOrBlank() || verifier.isBlank()) {
                Toast.makeText(this, "No se pudo completar la conexión con OpenRouter.", Toast.LENGTH_LONG).show()
                return
            }

            setBusy(true, "Conectando cuenta de OpenRouter...")
            lifecycleScope.launch {
                try {
                    val key = OpenRouterOAuth.exchangeCodeForKey(code, verifier)
                    settings.openRouterKey = key
                    settings.pendingPkceVerifier = ""
                    setBusy(false)
                    Toast.makeText(this@MainActivity, "OpenRouter conectado correctamente.", Toast.LENGTH_LONG).show()
                    showSettingsDialog()
                } catch (e: Exception) {
                    setBusy(false)
                    Toast.makeText(this@MainActivity, "Error OpenRouter: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun handleSelectedAudio(uri: Uri) {
        setBusy(true, "Copiando audio seleccionado...")
        currentSummary = ""
        updateDownloadButtonState()

        lifecycleScope.launch {
            var tempInputFile: File? = null
            try {
                val (copiedFile, displayName) = copyUriToCache(uri)
                tempInputFile = copiedFile
                currentAudioBaseName = displayName.substringBeforeLast(".").ifBlank { "audio" }

                val sizeMb = copiedFile.length() / (1024.0 * 1024.0)
                setBusy(
                    true,
                    String.format(Locale.getDefault(), "Procesando %s (%.1f MB)...", displayName, sizeMb)
                )

                val summary = AiPipeline.processAudio(
                    context = this@MainActivity,
                    audioFile = copiedFile,
                    settings = settings,
                    onProgress = { status ->
                        runOnUiThread {
                            binding.tvStatus.text = status
                        }
                    }
                )

                currentSummary = summary
                binding.tvSummary.text = summary
                binding.scrollSummary.scrollTo(0, 0)
                updateDownloadButtonState()
                setBusy(false)
                Toast.makeText(this@MainActivity, "Resumen listo. Ya puedes descargarlo arriba.", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                setBusy(false)
                binding.tvSummary.text = "Ocurrió un error al procesar el audio:\n\n${e.message}"
                Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                tempInputFile?.delete()
            }
        }
    }

    private suspend fun copyUriToCache(uri: Uri): Pair<File, String> = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(uri) ?: "grabacion.m4a"
        val ext = displayName.substringAfterLast(".", "m4a").lowercase(Locale.US)
        val outFile = File(cacheDir, "input_audio_${System.currentTimeMillis()}.$ext")

        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("No se pudo leer el archivo de audio seleccionado.")

        Pair(outFile, displayName)
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return null
    }

    private fun saveSummaryToUri(uri: Uri, text: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("No se pudo abrir el destino para guardar.")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Resumen guardado en .txt", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "No se pudo guardar: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setBusy(busy: Boolean, message: String = "") {
        binding.btnSelectAudio.isEnabled = !busy
        binding.statusContainer.visibility = if (busy) View.VISIBLE else View.GONE
        if (message.isNotEmpty()) {
            binding.tvStatus.text = message
        }
    }

    private fun updateDownloadButtonState() {
        val enabled = currentSummary.isNotBlank()
        binding.btnDownloadTxt.isEnabled = enabled
        binding.btnDownloadTxt.alpha = if (enabled) 1.0f else 0.45f
    }

    private fun showSettingsDialog() {
        val dialogBinding = DialogSettingsBinding.inflate(layoutInflater)

        dialogBinding.etOpenRouterKey.setText(settings.openRouterKey)
        dialogBinding.etGroqKey.setText(settings.groqKey)
        dialogBinding.etOpenAiKey.setText(settings.openAiKey)

        if (settings.openRouterKey.isNotBlank()) {
            dialogBinding.btnConnectOpenRouter.text = "OpenRouter conectado (reconectar)"
        }

        fun updateSections(useOpenAi: Boolean) {
            dialogBinding.sectionFree.visibility = if (useOpenAi) View.GONE else View.VISIBLE
            dialogBinding.sectionOpenAi.visibility = if (useOpenAi) View.VISIBLE else View.GONE
        }

        if (settings.useOpenAiMode) {
            dialogBinding.rbOpenAiMode.isChecked = true
        } else {
            dialogBinding.rbFreeMode.isChecked = true
        }
        updateSections(settings.useOpenAiMode)

        dialogBinding.rgMode.setOnCheckedChangeListener { _: RadioGroup, checkedId: Int ->
            updateSections(checkedId == R.id.rbOpenAiMode)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Ajustes de IA")
            .setView(dialogBinding.root)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                settings.useOpenAiMode = dialogBinding.rbOpenAiMode.isChecked
                settings.openRouterKey = dialogBinding.etOpenRouterKey.text?.toString().orEmpty()
                settings.groqKey = dialogBinding.etGroqKey.text?.toString().orEmpty()
                settings.openAiKey = dialogBinding.etOpenAiKey.text?.toString().orEmpty()
                Toast.makeText(this, "Configuración guardada.", Toast.LENGTH_SHORT).show()
            }
            .create()

        dialogBinding.btnConnectOpenRouter.setOnClickListener {
            settings.groqKey = dialogBinding.etGroqKey.text?.toString().orEmpty()
            val verifier = OpenRouterOAuth.generateCodeVerifier()
            settings.pendingPkceVerifier = verifier
            val authUri = OpenRouterOAuth.buildAuthUri(verifier)
            dialog.dismiss()
            startActivity(Intent(Intent.ACTION_VIEW, authUri))
        }

        dialogBinding.btnOpenRouterPrivacy.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openrouter.ai/settings/privacy")))
        }

        dialogBinding.btnOpenGroq.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.groq.com/keys")))
        }

        dialogBinding.btnPasteGroq.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (clipText.isNotEmpty()) {
                dialogBinding.etGroqKey.setText(clipText)
                Toast.makeText(this, "Llave pegada.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "El portapapeles está vacío.", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
    }
}
