package ai.muse.gadgeteverywhere

/**
 * The words that mean "show Muse". When a spoken message on the speech screen
 * says one of these, sending attaches a camera photo, so the answer can be
 * about what the camera sees. The transcript is on the device there, reviewed
 * before it is sent, so a word that matches by accident is seen before it
 * costs a photo. The wake-word note path cannot use this: it sends the
 * recording itself, and no transcript ever exists on the device to match
 * against (the on-device recognizer has no Chinese pack on this phone).
 */
object VisualAsk {
    private val WORDS = listOf("這是什麼", "幫我看", "看看", "看")

    fun wantsPhoto(text: String): Boolean = WORDS.any { text.contains(it) }
}
