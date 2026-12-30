package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Surface
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject

/** User-initiated speech input, with explicit local processing and send actions. */
class VoiceActivity : Activity(), RecognitionListener {
    private var recognizer: SpeechRecognizer? = null
    private lateinit var transcript: EditText
    private lateinit var status: TextView
    private lateinit var offline: CheckBox
    /** What [status] says before anything is pressed. */
    private lateinit var ready: String
    private var listening = false
    /** Listen was pressed while a call was still ending, and goes on by itself once that is over. */
    private var waiting = false
    /** After that, or at once without a call: Hey Muse is letting go of the microphone. */
    private var starting = false
    /** The words a photo could not be taken for; pressing Send again with them sends them on their own. */
    private var photoFailedText: String? = null
    private val callChanged: () -> Unit = { if (!callEnding()) { awaitCallEnd(false); startListening() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.voice_title), "", 28f))
        content.addView(Ui.bodyText(this).apply { text = getString(R.string.voice_help) })
        val localAvailable = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        offline = CheckBox(this).apply {
            text = getString(R.string.voice_offline)
            setTextColor(getColor(R.color.ink))
            isChecked = localAvailable
            isEnabled = localAvailable
        }
        content.addView(offline)
        ready = getString(if (localAvailable) R.string.voice_local_ready else R.string.voice_engine_online)
        status = Ui.bodyText(this).apply { text = ready }
        content.addView(status)
        transcript = EditText(this).apply {
            hint = getString(R.string.voice_transcript)
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.ink_dim))
        }
        content.addView(transcript)
        val listen = Ui.primaryButton(this, getString(R.string.voice_listen)).apply { setOnClickListener { startListening() } }
        content.addView(listen)
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_stop)).apply { setOnClickListener { if (waiting || starting) giveUpStart() else recognizer?.stopListening() } })
        val sendButton = Ui.primaryButton(this, getString(R.string.voice_send))
        sendButton.setOnClickListener {
            val text = transcript.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            giveUpStart()
            // Words that ask Muse to look take a photo with them, unless one already failed for these same words.
            if (VisualAsk.wantsPhoto(text) && photoFailedText != text) sendWithPhoto(text, sendButton)
            else sendText(text, null, null, sendButton)
        }
        content.addView(sendButton)
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_local_action)).apply {
            setOnClickListener {
                giveUpStart()
                val text = transcript.text.toString().trim().lowercase()
                val action = mapOf("pause" to "pause", "暫停" to "pause", "resume" to "resume", "繼續" to "resume", "stop" to "stop", "停止" to "stop")[text]
                if (action != null) LocalClient.execute(this@VoiceActivity, "media.control", JSONObject().put("action", action)) { status.text = it.toString(2) }
                else if (text.startsWith("scene ") || text.startsWith("場景 ")) {
                    LocalClient.execute(this@VoiceActivity, "automation.run", JSONObject().put("id", text.substringAfter(' '))) { status.text = it.toString(2) }
                } else status.setText(R.string.voice_local_commands)
            }
        })
        setContentView(scroll)
        listen.requestFocus()   // with a remote; the text field above it is for corrections
    }

    /** Sends [text] and shows the answer, as the Send button always has; [image] goes along when there is one. */
    private fun sendText(text: String, image: ByteArray?, mime: String?, button: View) {
        button.isEnabled = false
        status.setText(R.string.chat_answering)
        DeviceBridge.current?.emit("voice.text", JSONObject().put("text", forScenes(text)))
        ChatClient.send(this, text, image, mime) { result ->
            button.isEnabled = true
            if (isDestroyed) return@send
            status.text = if (result.optBoolean("ok")) ChatClient.replyText(result).ifBlank { getString(R.string.chat_no_reply) }
                          else getString(R.string.chat_failed, ErrorText.safe(this, result.optString("error", getString(R.string.err_no_detail))))
        }
    }

    /**
     * The words ask Muse to look (see [VisualAsk]): a photo is taken first and
     * sent with them, with the lens the standby screen last chose. A photo that
     * cannot be taken is said on the status line and the words stay unsent;
     * pressing Send again then sends them on their own.
     */
    private fun sendWithPhoto(text: String, button: View) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
            status.setText(R.string.voice_photo_permission)
            return
        }
        button.isEnabled = false
        status.setText(R.string.voice_photo_taking)
        StandbyCamera.capture(this, StandbyCamera.frontSelected(this),
            windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0) { file, _ ->
            if (isDestroyed) return@capture
            if (file == null) {
                button.isEnabled = true
                photoFailedText = text
                status.setText(R.string.voice_photo_failed)
                return@capture
            }
            Thread {
                val prepared = try { ImagePrep.forMuse(this, Uri.fromFile(file)) } catch (_: Exception) { null }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (prepared == null) {
                        button.isEnabled = true
                        photoFailedText = text
                        status.setText(R.string.voice_photo_failed)
                    } else sendText(text, prepared.first, prepared.second, button)
                }
            }.start()
        }
    }

    private fun startListening() {
        if (listening || busyWithCall()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!Hardware.recognizerAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        starting = true
        WakeWord.pause(WakeWord.SPEECH_SCREEN) { free ->
            starting = false
            if (listening) return@pause
            // One may have begun while the microphone was being freed.
            if (busyWithCall()) Unit else if (free) recognize() else status.setText(R.string.chat_voice_mic_failed)
            if (!listening) WakeWord.resume(WakeWord.SPEECH_SCREEN)
        }
    }
    /** A call has the microphone, and Android would take it away from the call. One that is only ending is waited for. */
    private fun busyWithCall(): Boolean {
        val ending = callEnding()
        awaitCallEnd(ending)
        if (!ending && !CallSession.isActive()) return false
        status.setText(if (ending) R.string.voice_call_ending else R.string.voice_in_call)
        return true
    }
    /** Hung up, but the engine is not done with it. */
    private fun callEnding() = CallSession.isActive() && !CallSession.isLive()
    private fun awaitCallEnd(wait: Boolean) {
        if (wait == waiting) return
        waiting = wait
        if (wait) CallSession.observe(callChanged) else CallSession.unobserve(callChanged)
    }
    /** Listen was pressed and the microphone is not open yet: once the user did something else it must not open by itself, nor the line promise it. */
    private fun giveUpStart() {
        if (!waiting && !starting) return
        awaitCallEnd(false)
        starting = false
        WakeWord.resume(WakeWord.SPEECH_SCREEN)   // and what waits for the microphone is dropped
        if (status.text.toString() == getString(R.string.voice_call_ending)) status.text = ready
    }
    private fun recognize() {
        try {
            recognizer?.destroy()
            recognizer = if (offline.isChecked && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                         else SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline.isChecked))
            listening = true
            status.setText(R.string.voice_recording)
        } catch (_: Exception) { status.setText(R.string.voice_unavailable) }
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 2) {   // the camera, asked for by a "show Muse" send: it goes ahead on the next press
            status.setText(if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) R.string.voice_photo_hint else R.string.voice_photo_permission)
            return
        }
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
        else status.setText(R.string.voice_permission)
    }
    /** The recognizer is done with the microphone. */
    private fun ended() { listening = false; WakeWord.resume(WakeWord.SPEECH_SCREEN) }
    override fun onResults(results: Bundle) {
        ended()
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        transcript.setText(text)
        photoFailedText = null
        // Said before anything is sent: words that ask Muse to look will carry a photo.
        status.setText(if (VisualAsk.wantsPhoto(text)) R.string.voice_photo_hint else R.string.voice_review)
    }
    override fun onPartialResults(results: Bundle) { transcript.setText(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()) }
    override fun onError(error: Int) { ended(); status.text = getString(R.string.voice_error, error) }
    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rms: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(type: Int, params: Bundle?) {}
    override fun onPause() { giveUpStart(); super.onPause() }
    /** Gives up again, because a press can still arrive between the two. */
    override fun onStop() { giveUpStart(); recognizer?.cancel(); ended(); super.onStop() }
    override fun onDestroy() { recognizer?.destroy(); super.onDestroy() }

    /** Scenes can answer a sent message at once, before Muse does. An event carries at most 8 KiB, and here up to 6 bytes a character. */
    private fun forScenes(text: String) = text.take(1000).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
}
