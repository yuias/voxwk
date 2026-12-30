package app.rly3h.voxwk.glass

import app.rly3h.voxwk.translate.LiveTurn
import app.rly3h.voxwk.translate.Speaker
import app.rly3h.voxwk.translate.TranslatorCallbacks

/** What the Glass HUD renders. The transport behind it is chosen separately. */
interface GlassDisplay {
  /** A session started; [conversation] is false for Listen. */
  fun begin(conversation: Boolean)

  /** Replace the HUD text. A provisional ([final] = false) update may be superseded; a final one stays up. */
  fun show(source: String, translation: String, final: Boolean)

  /** The session ended; clear the HUD. */
  fun end()
}

enum class GlassDisplayMode { TRANSLATION_ONLY, SOURCE_AND_TRANSLATION }

/**
 * Longest text of one HUD entry, in half-width columns (a CJK character is two). The Glass cuts off an entry that is
 * taller than its text area and has no scroll command. The area's real size is not measured: this is about two lines.
 */
private const val ENTRY_COLUMNS = 80

/**
 * Mirrors engine output to a [GlassDisplay] and delegates every callback to [inner], so the engines
 * stay unaware of Glass. Provisional updates closer together than [minProvisionalIntervalMs] are
 * dropped; the next one after the interval carries the latest text, and the turn's final always
 * follows, so nothing is lost. A final is sent at once. The Glass link rate-limits writes, hence
 * the interval.
 *
 * A turn longer than [ENTRY_COLUMNS] is shown as several finals: while its translation streams in, each full part is
 * sent as a final and the rest continues as the provisional, so the HUD moves on with the text.
 *
 * With [showMine] false, Conversation events of [Speaker.ME] are still delegated but not shown, so
 * the HUD keeps the partner's last text. Hidden events do not count toward the provisional interval.
 */
class GlassDisplayCallbacks(
  private val inner: TranslatorCallbacks,
  private val display: GlassDisplay,
  private val mode: GlassDisplayMode,
  private val showMine: Boolean = true,
  private val minProvisionalIntervalMs: Long = 250,
  private val clock: () -> Long = System::currentTimeMillis,
) : TranslatorCallbacks by inner {
  /** A turn's texts so far. Engines only append to them, so the sent parts are kept as offsets. */
  private class Shown(var source: String, var translation: String) {
    var sourceSent = 0
    var translationSent = 0
    val sourceRest get() = source.drop(sourceSent)
    val translationRest get() = translation.drop(translationSent)
  }

  // Callbacks may arrive from several engine threads, so all state is guarded by this lock.
  private val lock = Any()
  private val turns = HashMap<Long, Shown>()
  private var lastSentAt: Long? = null

  override fun onTurnStart(turn: LiveTurn) {
    inner.onTurnStart(turn)
    if (hidden(turn.speaker)) return
    synchronized(lock) {
      val shown = Shown(turn.transcript, turn.translation.orEmpty())
      turns[turn.id] = shown
      provisional(shown)
    }
  }

  override fun onTurnUpdate(id: Long, transcript: String?, translation: String?) {
    inner.onTurnUpdate(id, transcript, translation)
    synchronized(lock) {
      val turn = turns[id] ?: return
      transcript?.let { turn.source = it }
      translation?.let { turn.translation = it }
      while (columns(turn.translationRest) > ENTRY_COLUMNS) finalPart(turn, ENTRY_COLUMNS, ENTRY_COLUMNS)
      provisional(turn)
    }
  }

  override fun onTurnComplete(id: Long) {
    inner.onTurnComplete(id)
    synchronized(lock) {
      val turn = turns.remove(id) ?: return
      while (true) {
        val source = if (mode == GlassDisplayMode.TRANSLATION_ONLY) 0 else columns(turn.sourceRest)
        val translation = columns(turn.translationRest)
        val parts = (maxOf(source, translation) + ENTRY_COLUMNS - 1) / ENTRY_COLUMNS
        if (parts <= 1) break
        // Both texts are spread over the same number of entries, so a long source does not trail its translation.
        finalPart(turn, source / parts, translation / parts)
      }
      final(turn.sourceRest, turn.translationRest)
    }
  }

  override fun onPartial(text: String) {
    inner.onPartial(text)
    partial(text)
  }

  override fun onPartial(text: String, speaker: Speaker) {
    inner.onPartial(text, speaker)
    if (!hidden(speaker)) partial(text)
  }

  private fun hidden(speaker: Speaker?) = !showMine && speaker == Speaker.ME

  private fun partial(text: String) {
    if (text.isEmpty()) return
    synchronized(lock) {
      // The next utterance's partials arrive while a turn is still being translated. They would replace its text and
      // use up the interval of its updates.
      if (turns.values.any { it.translation.isNotEmpty() }) return
      provisional(Shown(text, ""))
    }
  }

  private fun provisional(turn: Shown) {
    val now = clock()
    val last = lastSentAt
    if (last != null && now - last < minProvisionalIntervalMs) return
    lastSentAt = now
    val source = turn.sourceRest
    show(source.take(partEnd(source, ENTRY_COLUMNS)), turn.translationRest, false)
  }

  private fun finalPart(turn: Shown, sourceColumns: Int, translationColumns: Int) {
    val source = turn.sourceRest.let { it.take(partEnd(it, sourceColumns)) }
    val translation = turn.translationRest.let { it.take(partEnd(it, translationColumns)) }
    turn.sourceSent += source.length
    turn.translationSent += translation.length
    final(source, translation)
  }

  private fun final(source: String, translation: String) {
    lastSentAt = clock()
    show(source, translation, true)
  }

  private fun show(source: String, translation: String, final: Boolean) =
    display.show(if (mode == GlassDisplayMode.TRANSLATION_ONLY) "" else source.trim(), translation.trim(), final)
}

/** East Asian text starts above the Hangul Jamo block; everything below it is about half as wide. */
private fun columns(codePoint: Int) = if (codePoint >= 0x1100) 2 else 1

private fun columns(text: String) = text.codePoints().map(::columns).sum()

/**
 * Where to end the part of [text] that fits in [maxColumns]: after the last space or CJK punctuation in its second
 * half, otherwise at the last character that fits. The whole text when it fits.
 */
private fun partEnd(text: String, maxColumns: Int): Int {
  var used = 0
  var at = 0
  var breakAt = 0
  while (at < text.length) {
    val c = text.codePointAt(at)
    used += columns(c)
    if (used > maxColumns) return if (breakAt > 0) breakAt else at
    at += Character.charCount(c)
    if (used * 2 >= maxColumns && (Character.isWhitespace(c) || c.toChar() in "。、！？")) breakAt = at
  }
  return at
}
