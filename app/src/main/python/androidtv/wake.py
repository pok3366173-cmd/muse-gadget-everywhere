"""Hey Muse: listen for the wake word, then run a voice call, as upstream's live wake loop does (cli.cmd_voice_call).

``run`` blocks on a worker thread until ``stop`` or an error that cannot be recovered from. Each round makes a new
upstream WakeWordInput over Kotlin's CallAudio (capture only); on a wake the CallAudio moves to its call phase
(``beginCall``: audio focus and the speaker), the call runs as its own task through ``voice._invoke``, and the
CallAudio goes back to listening (``endCall``). ``voice.hang_up`` ends only the call. One WakeWordDetector lives for
the whole run.

In this fork a wake runs no call by default (``note_mode``, on unless a caller turns it off): it records
what is said after the wake from the same WakeWordInput and sends it to Muse as a voice note
(``chat.send_voice``), for an account Muse will not take a call from. The events keep the call's shapes,
so the screens need no second vocabulary for it.

Nothing here logs audio, transcripts, tokens or node ids: logs and errors carry state changes and class names.
"""

from __future__ import annotations

import array
import asyncio
import collections
import io
import json
import logging
import math
import sys
import threading
import warnings
import wave

# Applies the library-location hooks; must come before upstream's wakeword module loads.
from androidtv import natives  # noqa: F401
from musegadget import wakeword
from musegadget.wakeword_input import WakeWordBacklogError, WakeWordInput

from androidtv import chat, service, voice

log = logging.getLogger(__name__)

WAKE_SPEECH_TIMEOUT_S = 5.0   # upstream cli.WAKE_SPEECH_TIMEOUT: a wake that hears no speech ends its call
SENSITIVITIES = frozenset({"low", "default", "high"})
CONNECTED_CHECK_S = 2         # per wake; capture keeps queueing inside upstream's 5 s slack
FAILURE_PAUSE_S = 1.0         # after call_failed, so a failure that repeats at once is not a busy loop
# Note mode is this fork's built-in default, not the caller's to remember: a caller that does not say
# (a screen from before the option existed, a settings store restored without it) still gets notes,
# never a call this account cannot take. The way back is explicit and stays: "note_mode": false
# (WakeWord.kt's wake_note_mode setting) dials again.
DEFAULT_OPTIONS = {"sensitivity": "default", "full_duplex": False, "note_mode": True}
NO_CALL_AUDIO = "Couldn't start call audio"
NOTE_SPEECH_RMS = 300          # a frame at this RMS is speech: upstream's own line for this audio (pcm_rms)
NOTE_SPEECH_TIMEOUT_S = 8.0    # a note waits this long for speech to start; it is not a call racing to connect
NOTE_TRAILING_SILENCE_S = 2.5  # speech is over after this much quiet
NOTE_MAX_S = 30.0              # a note's cap: 30 s of 24 kHz PCM16 is 1.44 MB of the 2 MB a note may be
NOTE_PREROLL_FRAMES = 13       # ~0.5 s from before speech starts is kept, so its first syllable stays whole
NOTE_SAMPLE_RATE = 24000       # CallAudio's rate (voice.AndroidAudio)
NOTE_WAIT_S = 5                # chat.send_voice's wait for an answer; the note is out before the wait begins
NOTE_NOT_SENT = "Couldn't send the voice note"
# chat.send_voice's words for a note that did not go out. Its "did not answer in time" is not here: by then the
# note is with Muse and only the answer is missing, which the chat itself still shows.
NOTE_FAILURES = frozenset({"Not connected to Muse", NOTE_NOT_SENT})
LISTEN_POLL_S = 0.02          # while only the words are waited for, which is all day; CallAudio keeps 320 ms

STOPPED = {"ok": True, "reason": "stopped"}

_lock = threading.Lock()
_running = False
_stop_requested = False
_loop = None
_stop_event = None
_listening = False
_in_call = False        # from the wake event until the call is over: voice.hang_up is accepted
_hung = False
_call_task = None


class _NoCallAudio(Exception):
    pass


class _NoteNotSent(Exception):
    pass


def run(audio, listener, options_json: str) -> str:
    """Listen for Hey Muse until ``stop``. Worker threads only; returns JSON."""
    global _running, _stop_requested
    try:
        options = _options(options_json)
    except (TypeError, ValueError):   # ValueError includes bad JSON
        return _error_name("ValueError")
    with _lock:
        if _running or not voice.claim(_hang_up):
            return _error_name("InProgress")
        _running, _stop_requested = True, False
    detector = None
    try:
        try:
            detector = _create_detector(options["sensitivity"])
        except Exception as exc:
            return _error(exc)
        with _lock:
            stopped = _stop_requested
        if stopped:   # stop() came while the detector was being created
            return _result(STOPPED)
        return _result(asyncio.run(_main(audio, listener, detector, options)))
    except Exception as exc:
        return _error(exc)
    finally:
        if detector is not None:
            try:
                detector.close()
            except Exception as exc:
                log.warning("could not close wake word detector (%s)", type(exc).__name__)
        with _lock:
            _running = _listening = _in_call = False
        voice.release()


def stop() -> bool:
    """Stop listening and end a call in progress (from any thread). False if nothing is running."""
    global _stop_requested
    with _lock:
        if not _running:
            return False
        _stop_requested = True
        loop, event = _loop, _stop_event
    if loop is not None:
        try:
            loop.call_soon_threadsafe(event.set)
        except RuntimeError:   # the loop just closed: the run is ending
            pass
    return True


def listening() -> bool:
    """True only while waiting for the wake word."""
    with _lock:
        return _listening


def _hang_up() -> bool:
    """voice.hang_up while this run owns the busy state: end the wake call only."""
    global _hung
    with _lock:
        if not _in_call:
            return False
        if _hung:
            return True
        _hung = True
        loop = _loop
    try:
        loop.call_soon_threadsafe(_cancel_call)
    except RuntimeError:   # the loop just closed
        pass
    return True


def _cancel_call() -> None:
    with _lock:
        task = _call_task
    if task is not None:
        task.cancel()


def _options(options_json: str) -> dict:
    options = json.loads(options_json)
    if not isinstance(options, dict) or set(options) - set(DEFAULT_OPTIONS):
        raise ValueError("unknown wake options")
    options = {**DEFAULT_OPTIONS, **options}
    if options["sensitivity"] not in SENSITIVITIES:   # also keeps a non-string out of the set test
        raise ValueError("sensitivity must be low, default or high")
    if not isinstance(options["full_duplex"], bool):
        raise ValueError("full_duplex must be true or false")
    if not isinstance(options["note_mode"], bool):
        raise ValueError("note_mode must be true or false")
    return options


def _create_detector(sensitivity: str):
    # The settings screen already explains that Hey Muse is experimental (C5).
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", wakeword.ResearchWakeWordWarning)
        return wakeword.WakeWordDetector(sensitivity=sensitivity)


def _result(outcome: dict) -> str:
    return json.dumps(outcome)


def _error_name(name: str) -> str:
    log.warning("hey muse: %s", name)
    return json.dumps({"ok": False, "error": name})


def _error(exc: BaseException) -> str:
    return _error_name(type(exc).__name__)


def _failure(exc: BaseException) -> dict:
    return {"ok": False, "error": type(exc).__name__}


async def _main(audio, listener, detector, options) -> dict:
    global _loop, _stop_event, _listening, _in_call
    stop_event = asyncio.Event()
    with _lock:
        _loop, _stop_event = asyncio.get_running_loop(), stop_event
        if _stop_requested:
            stop_event.set()
    try:
        while True:
            if stop_event.is_set():
                return STOPPED
            source = voice.AndroidAudio(audio, LISTEN_POLL_S)
            wake_input = WakeWordInput(source.frames(), detector, realtime=True)
            try:
                final, pause = await _round(source, wake_input, listener, options, stop_event)
            finally:
                await wake_input.aclose()
            if final is not None:
                return final
            if pause and await _stopped_within(stop_event, FAILURE_PAUSE_S):
                return STOPPED
    except Exception as exc:
        # Kotlin may close the audio at the same moment as it stops: that is still a stop.
        if stop_event.is_set():
            return STOPPED
        log.warning("hey muse stopped: %s", type(exc).__name__)
        return _failure(exc)
    finally:
        with _lock:
            _loop = _stop_event = None
            _listening = _in_call = False


async def _stopped_within(stop_event: asyncio.Event, seconds: float) -> bool:
    try:
        await asyncio.wait_for(stop_event.wait(), seconds)
    except asyncio.TimeoutError:
        return False
    return True


async def _until_stop(task: asyncio.Task, stop_event: asyncio.Event) -> bool:
    """Wait for ``task``. On a stop, cancel it and wait until it is over (a call sends its end-call): True."""
    stopper = asyncio.ensure_future(stop_event.wait())
    try:
        await asyncio.wait({task, stopper}, return_when=asyncio.FIRST_COMPLETED)
    finally:
        stopper.cancel()
    if task.done():
        return False
    task.cancel()
    await asyncio.wait({task})
    if not task.cancelled():
        task.exception()   # seen: nobody else will read it
    return True


async def _round(source, wake_input, listener, options, stop_event):
    """One listening round and the call it may lead to. Returns (final result or None, pause before listening)."""
    global _listening
    with _lock:
        _listening = True
    voice._emit(listener, {"type": "listening"})
    log.info("hey muse: listening")
    waiting = asyncio.ensure_future(wake_input.wait())
    try:
        stopped = await _until_stop(waiting, stop_event)
    finally:
        with _lock:
            _listening = False
    if stopped:
        return STOPPED, False
    if not waiting.result():   # the capture ended without a wake
        raise voice.AudioStopped("audio capture ended")
    return await _wake_call(source, wake_input, listener, options, stop_event)


async def _wake_call(source, wake_input, listener, options, stop_event):
    global _in_call, _hung, _call_task
    with _lock:
        _in_call, _hung, _call_task = True, False, None
    source.poll_s = voice.FRAME_POLL_S   # the call goes on with the same capture
    try:
        log.info("hey muse: wake")
        voice._emit(listener, {"type": "wake"})
        state = {}
        if options["note_mode"]:
            task = asyncio.ensure_future(_note(wake_input, listener, stop_event))
        else:
            task = asyncio.ensure_future(_call(source, wake_input, listener, options, state, stop_event))
        with _lock:
            _call_task = task   # a hang-up since the wake is cancelled by its callback, which runs after this
        await _until_stop(task, stop_event)
        with _lock:
            hung = _hung
        if options["note_mode"]:
            return _note_outcome(task, hung, stop_event, listener)
        return _outcome(task, state.get("call"), hung, stop_event, listener, source._bridge)
    finally:
        with _lock:
            _in_call, _call_task = False, None


def _outcome(task, call, hung: bool, stop_event, listener, bridge):
    if stop_event.is_set():
        voice._emit(listener, {"type": "call_ended", "reason": "stopped"})
        return STOPPED, False
    exc = asyncio.CancelledError() if task.cancelled() else task.exception()
    if isinstance(exc, voice.CallRefused):   # there never was a call, so nothing can still be open: listen again
        if hung:
            return _call_ended(listener, "hung_up"), False
        _call_failed(listener, exc)
        return None, True
    # A call whose end-call was not confirmed may still be open: no second call after it. (cleanup_cancelled
    # alone is not that: upstream sets it when a hang-up reaches a clean-up that then completes.)
    unconfirmed = getattr(call, "cleanup_error", None)
    if unconfirmed is not None:
        _call_failed(listener, unconfirmed, f"The call failed ({type(unconfirmed).__name__})")
        return _failure(unconfirmed), False
    if exc is None:
        return _call_ended(listener, task.result()), False
    if hung:   # any other failure only says what the call met first, as in voice._run
        return _call_ended(listener, "hung_up"), False
    if isinstance(exc, voice.AudioStopped):
        if bridge.isActive():   # only the call phase ended (the speaker lost its focus): capture goes on
            _call_failed(listener, exc, voice.CALL_AUDIO_STOPPED)
            return None, True
        _call_failed(listener, exc)   # the capture is gone
        return _failure(exc), False
    _call_failed(listener, exc)
    return None, True


def _call_ended(listener, reason: str):
    log.info("hey muse: call ended: %s", reason)
    voice._emit(listener, {"type": "call_ended", "reason": reason})
    return None


def _call_failed(listener, exc: BaseException, text: str | None = None) -> None:
    log.warning("hey muse: call failed (%s)", type(exc).__name__)
    if text is None:
        text = NO_CALL_AUDIO if isinstance(exc, _NoCallAudio) else voice.error_text(exc)
    code = voice.error_code(exc)
    voice._emit(listener, {"type": "call_failed", "error": text, **({"code": code} if code else {})})


async def _call(source, wake_input, listener, options, state, stop_event) -> str:
    """One wake call: the connection check, the CallAudio's call phase, then upstream's call."""
    voice._emit(listener, {"type": "state", "state": "connecting"})
    # Not on the loop: capture keeps queueing meanwhile. Before beginCall, so a wake without a connection never
    # takes audio focus from the TV's media.
    try:
        await voice._in_thread(lambda: service.with_session(voice._nothing, CONNECTED_CHECK_S))
    except Exception:
        raise voice._NotConnected from None
    began = False
    try:
        began = True   # endCall follows every started beginCall, which is waited for even when cancelled
        if not await voice._in_thread(source._bridge.beginCall, uninterruptible=True):
            raise _NoCallAudio
        call_options = {**voice.DEFAULT_OPTIONS, "full_duplex": options["full_duplex"]}
        return await voice._invoke(
            source, True, listener, call_options, source=wake_input,
            call_extra={"speech_timeout": WAKE_SPEECH_TIMEOUT_S, "speech_after_bytes": wake_input.preroll_bytes},
            on_call=lambda call: _call_made(call, state, stop_event))
    finally:
        if began:
            try:
                source._bridge.endCall()
            except Exception as exc:
                log.warning("could not end the call audio (%s)", type(exc).__name__)


def _call_made(call, state, stop_event) -> None:
    """Python 3.11's wait_for can swallow a cancel that arrives as its inner await finishes: a hang-up or stop
    that was asked for must not start the call."""
    state["call"] = call
    with _lock:
        hung = _hung
    if hung or stop_event.is_set():
        raise asyncio.CancelledError


async def _note(wake_input, listener, stop_event) -> str:
    """One wake in note mode: record what is said after the wake and send it to Muse as a voice note.

    The note goes on the service's session, as a note recorded on the chat screen does. Returns the
    call_ended reason: "voice_note" when the note went out, "no_speech" when nobody spoke, and
    "capture_backlog" when the capture outran the recording, as a call that meets it ends.
    """
    voice._emit(listener, {"type": "state", "state": "connecting"})
    # As _call checks before beginCall: a wake without a connection records nothing.
    try:
        await voice._in_thread(lambda: service.with_session(voice._nothing, CONNECTED_CHECK_S))
    except Exception:
        raise voice._NotConnected from None
    try:
        pcm = await _record(wake_input)
    except WakeWordBacklogError:
        return "capture_backlog"
    if pcm is None:
        return "no_speech"
    if stop_event.is_set():   # stopped while recording: the words were never asked to be sent
        raise asyncio.CancelledError
    result = await voice._in_thread(lambda: chat.send_voice(_wav(pcm), NOTE_WAIT_S))
    if not result.get("ok") and result.get("error") in NOTE_FAILURES:
        raise _NoteNotSent(result["error"])
    log.info("hey muse: voice note sent")
    return "voice_note"


def _note_outcome(task, hung: bool, stop_event, listener):
    """A note is not a call: nothing can still be open on Muse's side, so every ending listens again."""
    if stop_event.is_set():
        voice._emit(listener, {"type": "call_ended", "reason": "stopped"})
        return STOPPED, False
    exc = asyncio.CancelledError() if task.cancelled() else task.exception()
    if exc is None:
        return _call_ended(listener, task.result()), False
    if hung:   # any other failure only says what the hang-up met first, as in _outcome
        return _call_ended(listener, "hung_up"), False
    if isinstance(exc, _NoteNotSent):
        _call_failed(listener, exc, NOTE_NOT_SENT)
        return None, True
    _call_failed(listener, exc)
    return None, True


async def _record(wake_input) -> bytes | None:
    """The frames after a wake, from just before speech starts until it trails off.

    None when nobody starts speaking within NOTE_SPEECH_TIMEOUT_S. The input first yields its
    preroll, the wake word itself: those bytes are skipped, so a pause to gather breath after
    the words is not mistaken for the end of the note. The preroll's tail is still kept as the
    pre-speech buffer, though: the detector fires after the wake word has ended, so speech that
    follows at once can already be under way inside the preroll, and its first syllable must
    not be skipped away with the wake word itself.

    Speech is a frame's RMS at NOTE_SPEECH_RMS, the line upstream's call draws for this same
    audio. A peak line (this fork's first try) asks one frame for a spike a real voice at a
    conversational distance rarely makes, so a whole sentence could pass unheard.
    """
    kept = bytearray()
    recent: collections.deque = collections.deque(maxlen=NOTE_PREROLL_FRAMES)
    skip = wake_input.preroll_bytes
    speech = False
    silent_s = 0.0
    heard_s = 0.0
    async for frame in wake_input:
        frame = bytes(frame)
        if skip > 0:
            take = min(skip, len(frame))
            skip -= take
            if take == len(frame):
                recent.append(frame)   # pre-speech buffer only: never speech, never counted
                continue
            frame = frame[take:]
        seconds = len(frame) / (2 * NOTE_SAMPLE_RATE)
        heard_s += seconds
        loud = _rms(frame) >= NOTE_SPEECH_RMS
        if not speech:
            recent.append(frame)
            if loud:
                speech = True
                for old in recent:
                    kept.extend(old)
                recent.clear()
            elif heard_s >= NOTE_SPEECH_TIMEOUT_S:
                return None
            continue
        kept.extend(frame)
        silent_s = 0.0 if loud else silent_s + seconds
        if silent_s >= NOTE_TRAILING_SILENCE_S or heard_s >= NOTE_MAX_S:
            break
    return bytes(kept) if speech else None


def _rms(frame: bytes) -> float:
    """The frame's root-mean-square level, as upstream's pcm_rms reckons it for the same audio."""
    samples = array.array("h")
    samples.frombytes(frame[: len(frame) // 2 * 2])
    if sys.byteorder == "big":
        samples.byteswap()
    if not samples:
        return 0.0
    return math.sqrt(sum(sample * sample for sample in samples) / len(samples))


def _wav(pcm: bytes) -> bytes:
    """A WAV of CallAudio's 24 kHz PCM16 mono, as chat.send_voice asks for."""
    out = io.BytesIO()
    with wave.open(out, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(NOTE_SAMPLE_RATE)
        wav.writeframes(pcm)
    return out.getvalue()
