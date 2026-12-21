# Features

DictationApp for Android is the phone counterpart of the Windows tray app. Where Windows has a hotkey and the
Flow bar, Android has a floating bubble; everything behind it (streaming, cleanup, rules, dictionary, history) is
the same design and, in `core/`, a line-by-line port of the same code.

## The bubble

| Feature | Behaviour |
|---|---|
| When it appears | An editable text field has focus and the on-screen keyboard is open (Wispr Flow's rule). Settings › Bubble › "Only while the keyboard is open" can be switched off for hardware keyboards. It never appears in password, PIN, number, phone or date fields, or in apps listed under "Hide the bubble in these apps". While recording it stays visible even if the keyboard closes. |
| Where it sits | On the left or right edge, a set distance above the top of the keyboard. Dragging it moves it; on release it snaps to the nearest edge and the height above the keyboard is remembered. |
| Size and opacity | Size 50–160% of 44 dp; idle opacity 20–100% (default 80%, Wispr Flow's default). It is always fully opaque while dictating. A live preview in Settings shows both. |
| Shrink when idle | Optional: after five seconds without use it shrinks toward the edge; any touch restores it. |
| Tap | Start hands-free. The pill shows **✕** to discard, the live level and **✓** to insert. Tapping the middle also inserts. |
| Next recording | Once the microphone stops, tap or hold again while the first dictation finishes. The bubble controls the new recording. Delivery follows recording order. A third recording must wait until the first finishes. |
| Hold | Push-to-talk: dictation starts 150 ms after the finger goes down (so a drag is never mistaken for a press), release to insert. Sliding the finger more than about two bubble widths away turns it grey with a cross; releasing there discards. A hold shorter than 300 ms counts as a tap and continues hands-free, the same 300 ms threshold the Windows hotkey uses. |
| Discarding | Only while recording (✕, or sliding away before releasing). Once the dictation stops recording (release, ✓ or the time limit) it always finishes into the field or onto the clipboard and is kept in History. |
| Drag to hide | While dragging, a **Hide 10 min** target appears at the bottom; dropping the bubble on it snoozes it for ten minutes. The Home screen shows a "Bubble is hidden · Show now" card. |
| Level bars | Scaled to how loudly you speak: the bubble learns your average speaking level as you talk (the first second of speech sets it, and it keeps adjusting), so your ordinary speech fills most of the bars whichever microphone you use and however far away you hold the phone. Silence and the room's background noise leave them at the bottom. |
| Network trouble | A connection that cannot be made or drops never ends the recording: the microphone goes on, the stream reconnects with a growing delay (0.5 s doubling to 4 s) and sends again the audio no finished turn covers, so nothing said during the outage is lost and the new session's turns join the old. The bubble turns amber meanwhile. If the connection is still down when you finish, it gets 3 s more; then the dictation is saved in History with its audio, a toast says so, and a WorkManager job transcribes it again once the phone is online (as a foreground job with a quiet "Transcribing a saved dictation" notification, so a long recording is not cut off at WorkManager's ten-minute limit; up to 8 tries, with a toast; the text is copied to the clipboard only if that is within 90 s of the dictation's end, otherwise it waits in History as "Transcribed"). The recording is written to a file even with "Store audio" off, and deleted once the dictation is safely in. |
| States | Dark with a white microphone when idle; grey when there is no network; red with five level bars while listening (amber while the connection is down); breathing blue while finishing, cleaning up and inserting; an amber ring when cleanup was skipped, a red ring on failure, a shake when nothing was heard or a recording cannot start. |
| Haptics | A tick when dictation starts, a click when it stops; can be switched off. |

## Dictating

The microphone starts when the press is confirmed. Audio buffers until AssemblyAI accepts the stream.
Release stops capture even if the connection is still opening. The time limit defaults to 20 minutes.
You can choose 1–180 minutes.

Settings › API & models defaults to **Realtime Agent 3.7 · manual**. Finishing a recording ends the turn.
Version 0.7.0 switches every existing Universal-3.5 Pro selection once, including deliberate choices.
You can switch back to Pro. Universal Streaming and both Agent modes keep their saved selections.
Manual mode skips the extra silence at the end. A confirmed final turn lets cleanup begin before the session summary.
If the ending is uncertain or too much audio is waiting, the app waits for that summary.
If the app cannot confirm the end of the transcript, it saves the recording for Retry.

## Where the text goes

| Situation | Result |
|---|---|
| A normal text field has focus (default "Type into the field") | The text is spliced in at the cursor (replacing any selection) through the accessibility API, then read back to confirm. The clipboard is untouched. |
| The field rejects a direct write without changing, is web content, or the app rule says Paste | The text is put on the clipboard and pasted. Android does not let a background app read the clipboard, so the previous contents cannot be restored. |
| An empty field that reports its placeholder as its text (WhatsApp's "Message" box and "Ask Meta AI or Search" bar) | Recognised as empty, so the placeholder is not copied into the text. A field with a cursor (the search bar) is pasted into at that cursor; the chat box, which refuses a paste and which Android reports as empty, gets the dictation as its text, leaving the clipboard alone. |
| A field that only looks like such a stand-in (short text, no cursor) but is not proven empty | Its text is kept (it may be a draft), the dictation goes at its end and is also copied, and an "Inserted and copied" toast says so: if that text was a placeholder, clear the field and paste. |
| Gmail's compose screen (Subject and body) | Gmail marks it as sensitive, which Android 14+ hides from every accessibility service not declared an accessibility tool; the bubble's service is declared one, so it sees Gmail's fields. The body is a web editor: the dictation is pasted at the cursor and the signature keeps its formatting. |
| The field lost focus or the app cannot verify an accepted write | Clipboard only. Check the field before pasting. A delayed write may still arrive. |
| Sentences and pauses | Automatic turn detection requests at least 1 s of silence. Longer pauses to think still end a turn, so the cleanup (Light and above) is told where each pause was, with the transcriber's full stop there removed, and rejoins the sentence when the words after the pause continue it. Real sentence ends and names are restored; the inserted text and History never contain the pause markers. |
| The field accepts neither | The text stays on the clipboard and a toast says so. |
| No text field has focus, or the focused field is a password | Clipboard only, with a toast. |
| Focus moved to another field | The new field can receive text if its writing settings match. Different settings send the text to the clipboard for review. During overlapping dictations the earlier one stays tied to its original field. |
| Spacing | DictationApp checks the surrounding text for spaces. A list starts on a new line. Sentence starts keep recognised lowercase acronyms and identifiers such as `btw` and `item_id`. |

## Dictation for another app

Decrastination's chat mic asks DictationApp for the words instead of Android's speech screen. DictationApp shows its
own pill at the bottom of the screen, over the dimmed chat: the words as they are heard, ✕, the level bars and ✓.
It starts hands-free, runs the same transcription, cleanup (that app's rule, or the defaults) and History as the
bubble, and hands the text back to the chat, which puts it after its draft. Back is ✕ while it records. Leaving the
screen while it records finishes the dictation, as ✓ would. If the chat has closed by the time the text is ready,
the text goes onto the clipboard with a toast. It works with the bubble's service off. Only Decrastination may ask;
a dictation already running refuses it with a toast.

## Cleanup, tone, app rules, dictionary

Choose None, Light, Medium or High cleanup and a Neutral, Formal or Casual tone.
None with Neutral uses local formatting unless you request shortening, another edit or a custom AI hint.
Fast local cleanup is on by default. It can handle short, simple replies after transcription.
A spoken bullet list with a count and one word per item can also finish locally.
It can include a short heading such as “Packing list”.
Formal tone, High cleanup, spoken corrections and complex sentences normally request a remote edit.
Transcription still sends audio to AssemblyAI.

Remote cleanup uses British English spelling for English prose and keeps other languages as spoken.
Fast replies and local fallback convert common spellings such as “favourite”, “colour” and “organise”.
Local formatting skips spelling changes when the transcriber identifies another language.
If no language is reported, it looks for common English words before changing spellings.
It leaves possible names and context-dependent choices such as “program” and “programme” alone.
Saved dictionary terms and replacements take priority. The raw transcript stays unchanged.

Local formatting handles spoken punctuation, “scratch that”, bullets and numbered lists.
Try “first, prepare the draft, second, check the spelling”. Phrases like “a full stop” stay in the text.
The formatter protects recognised links, code, quotes and dictionary terms from automatic substitutions.

At the start of a bullet, `- 2. Cables.` becomes `- 2 cables`. Decimal quantities and numbered lists keep their meaning.
The validator treats “45 boxes— no, 54 boxes” and “45 boxes. No. 54 boxes” as corrections to 54 boxes.
It checks that a later “do not” survives. If the model edit fails, local formatting may retain both counts.

Each remote model gets up to four seconds within an eight-second total.
The default order is GPT-6 Luna Fast (`gpt-6-luna`), then Claude Haiku 5.5 (`claude-haiku-5-5`).
Either cleanup key works on its own. A missing key or HTTP 401 skips that provider for this request.
A timeout, unavailable model or rejected edit allows the next model to try.

Only `gpt-6-luna` uses OpenAI. All other model IDs use the Anthropic endpoint you configure.
Choose the primary model and list fallback IDs in order under Settings › API & models.
**Test keys** checks the selected models with available keys and reports missing credentials.

The app checks for replies, refusals, missing list items, changed quantities, units, date words and negations.
These checks can miss errors. If no model produces an acceptable edit, the app uses local formatting.

App rules match an Android **package name** (wildcards `*` `?`, picked from a list of installed apps) or a
**website host** read from the address bar of Chrome, Edge, Brave, Vivaldi, Opera, Firefox, Samsung Internet or
DuckDuckGo. A website rule beats an app rule, which beats the defaults.

The list starts **empty**: every app follows the default tone and cleanup (Settings › Style) and the default
insertion method (Settings › General). **Add app** opens the list of installed apps and starts the new rule from
your current defaults, so you only change what should differ; **Add website** does the same for a browser host.
Useful examples:

| Target | Tone | Level | Insertion |
|---|---|---|---|
| Gmail, Outlook, Word, Google Docs (apps) | Formal | Medium | Paste (keeps signatures and formatting) |
| mail.google.com, docs.google.com | Formal | Medium | |
| WhatsApp, Messages, Teams, Slack, Signal | Casual | Light | |
| Termux | Neutral | None | |

Version 0.1.0 seeded rules like these; settings schema 2 removes them on upgrade while they are still seeds (tone
and level may differ). A seeded rule whose insertion method, hint or on/off switch you changed is kept, as is every
rule for another app.

### Writing options

- **Acronyms** converts “by the way” to “btw”. It defaults to on for Casual in WhatsApp, WhatsApp Business and whatsapp.com.
- **Short words in Casual** can turn “tomorrow” into “tmrw”. **Omit the final full stop** removes a closing period.
- **Shorten every dictation** asks the model to tighten the wording.
  **Acronyms** and **Short words in Casual** still control those substitutions independently.
- These last three options default to off. Use **Default** to inherit an option.
  **Try a phrase** previews this rule with your defaults. It excludes AI edits and other rules.

### Dictionary and transfer

The app selects up to 100 saved terms of at most 50 characters each. Starred terms take priority.
Within each group it favours matches to the app, window title, website host and available transcript.
Technical contexts also favour filenames. Usage and recency break ties. Ranking happens locally.
The app sends selected terms to AssemblyAI and includes selected spellings in remote cleanup requests.

Save `processTabPanels.test.ts` to restore the filename from “process tab panels dot test dot t s”
or `process-tab-panels.test.ts`. If two saved names match, the formatter leaves the ambiguous spelling alone.
It also recognises “Whisper Flow” as `Wispr Flow` and restores commands such as `pnpm build` and `pnpm dev`.
Explicit corrections and exact saved spellings take priority.

**Correct last dictation** suggests terms from your edits.
Turn on **Remember corrections** to save selected replacements too. Check each suggestion before saving.
In **Edit corrections**, put one pair such as `git hub => GitHub` on each line. Edit or delete a line to change it.
A matching website correction overrides an app correction. Both override the dictionary correction.

**Export** writes terms, stars, corrections and rules as plain JSON. Keep this file private.
It includes hints and targets. It excludes API keys, history, audio and usage statistics.
**Import** previews counts before merging. It keeps stars, replaces matching corrections and rules, and skips Windows process targets.
Website rules transfer between platforms. Insertion methods are platform-specific.

## History

Open a saved transcript and choose **Clean again** or **Shorten**. Both request a new model edit of the raw text.
They use the saved writing options and current dictionary and global corrections. Audio is unnecessary.
**Copy preview** leaves the original record unchanged. New records store the website host in the address field.

Search by word prefix. Each record offers playback, Copy, Undo AI edit and Delete where applicable.
**Insert** puts DictationApp in the background and checks the focused field as it would for live dictation.
**Retry** streams saved audio from failed or pending dictations and copies the result.
An incomplete retry keeps the earlier words. At startup, the app recovers interrupted recordings for Retry.

Settings › History & privacy controls **Store audio** and separate text and audio retention periods.
Choose 24 hours, 14 days or forever. The app checks retention at startup and hourly, including orphaned recordings.
**Delete all history** removes every dictation, recording and log.

## Privacy and cost

AssemblyAI receives the audio and selected dictionary terms. Replies selected for local cleanup skip the transcript upload.
While you speak, the app may warm a provider connection without sending the transcript.
Remote cleanup sends the transcript, selected terms, app name, website host if available and any writing hint.
If the first edit fails validation or the request times out, another provider may receive the same text.
The app sends `store: false` with OpenAI requests. Each provider has its own data handling policies.
Android Keystore protects the saved keys. Keep exported writing profiles private.

History estimates transcription from session duration. It uses $0.45 per hour for Pro and both agent modes,
and $0.15 per hour for Universal Streaming. A late billing summary can change the estimate after delivery.

The app uses these USD rates per million tokens for accepted cleanup edits.

| Model | Uncached input | Output |
|---|---|---|
| GPT-6 Luna Fast | $0.20 | $1.00 |
| Claude Haiku 5.5 | $0.10 | $0.50 |

History counts cache reads at 10% of the input rate and cache writes at 125%.
Unrecognised models contribute zero to the estimate. Rejected attempts, key tests and previews can incur separate charges.
Check provider dashboards for actual charges.

## Settings

Bubble · Style (default tone and level) · Dictionary · App rules · API & models (AssemblyAI, OpenAI and
Anthropic keys, Test keys, speech model, Anthropic endpoint, cleanup model and fallbacks) · Audio (input device: the phone's own
microphone by default, even while a headset is connected; a chosen wired, USB or Bluetooth headset; a chosen
Bluetooth headset is switched to its call microphone, with the phone's recording until that is up; a live level
test that says which microphone is recording) · General (insertion method, dictation limit, language codes, saved
when you finish typing) · History & privacy · About (version, share today's log). A setting that cannot be saved
(storage full) stays as it was and a toast says so.

## Not carried over from Windows

| Windows | Android | Why |
|---|---|---|
| Hotkey chord, double-tap, arrow keys, "accept injected keys" | Tap and hold on the bubble | No keyboard shortcut exists across Android apps. |
| Flow bar Full / Minimal / Hidden | The bubble only | Requested: no full floating window on Android. |
| Tone/level chips and "Remember tone and cleanup changes" | Default style and app rules in Settings | Without the full bar there is nowhere to change the style mid-dictation, so the setting would have no effect. |
| Clipboard snapshot and restore | Type directly by default | Android 10+ forbids background clipboard reads. |
| Elevation detection | Password detection | Android has no elevated windows; secret fields are the equivalent "do not type here" case. |
| Autostart, Velopack updater, GitHub token | — | Android restarts accessibility services itself; the APK is installed by hand. |
