# Manual test checklist

Run on a real phone after `adb install -r app-debug.apk`. For each app row: the bubble appears with the
keyboard, tap and hold both insert, spacing is right after a second dictation, and the history record shows the
right app, tone and status.

## Version 0.7.0

- [ ] Confirm a fresh installation uses Realtime Agent 3.7 manual.
- [ ] Upgrade a Pro installation. Check that manual is selected. Switch back to Pro, restart and check it stays selected.
- [ ] Upgrade with automatic Agent or Universal Streaming selected. Check the model stays unchanged.
- [ ] In manual mode, finish a short phrase before any partial text appears. Check the complete ending in History.
- [ ] Pause for ten seconds, add another word and stop. Check that the last word survives or the recording awaits Retry.
- [ ] Check “Send 45 boxes— no, 54 boxes” and “Send 45 boxes. No. 54 boxes.” An accepted correction keeps 54.
- [ ] Say “bullet point two cables, bullet point one charger”. Check for `- 2 cables` and `- 1 charger`.
- [ ] Save `processTabPanels.test.ts`. Check “process tab panels dot test dot t s” and `process-tab-panels.test.ts` restore its spelling.
- [ ] Check “Whisper Flow”, “p n p m build” and “p n p m dev” become `Wispr Flow`, `pnpm build` and `pnpm dev`.
- [ ] In a test profile with over 100 terms, star a rare filename. Check its spoken form restores the saved spelling.
- [ ] Repeat with an unstarred filename matching the active window title. Check for the exact spelling in History.
- [ ] Restore the original speech model and remove the test terms.

## Setup

- [ ] Home lists AssemblyAI key, Microphone, Bubble, Messages, optional cleanup key and Keep running.
- [ ] On upgrade to 0.6.0, the standard Haiku-only setup becomes `gpt-6-luna` followed by `claude-haiku-5-5`. Custom setups stay intact.
- [ ] In Settings › API & models, **Test keys** reports each available provider separately. A missing or rejected key leaves the other provider available.
- [ ] Use the README’s debug import for one key. Check that `files/keys.json` disappears and the other saved keys still work.
- [ ] Accessibility service switched on (sideloaded APK: App info › ⋮ › Allow restricted settings first).
- [ ] Home says "Ready" and the "Try it" field shows the bubble when tapped.

## Bubble

- [ ] Appears when the keyboard opens in a text field; disappears when the keyboard closes.
- [ ] Not shown in a password field, a PIN field, a phone-number field or a calculator.
- [ ] Size and opacity sliders change the preview and the real bubble; opacity returns to 100% while dictating.
- [ ] Drag to the other edge: snaps, and stays there next time. Height above the keyboard is remembered.
- [ ] Drag onto "Hide 10 min": bubble disappears; Home shows "Bubble is hidden"; "Show now" brings it back.
- [ ] Shrink when idle: shrinks after 5 s, restores on touch.
- [ ] Airplane mode: bubble turns grey.
- [ ] The hands-free pill stays at the bubble height. There is no button or reserved gap below ✓.

## Dictating

- [ ] Tap: pill with ✕ / level / ✓; ✓ inserts; ✕ discards (no history record).
- [ ] After ✓ or a release, nothing discards any more: the bubble breathes blue and the text arrives.
- [ ] Release right after the press, before the bubble turns red: the words said are inserted, and words spoken
      after the release are not in the text.
- [ ] Switch the accessibility service off while recording: History has a Failed "Interrupted" record with Retry.
- [ ] Kill the app while recording (`adb shell run-as com.thomaswcode.dictationapp kill -9 <pid>`, or restart the
      phone): Android restarts it, a "Dictation recovered" toast appears, and History has a Failed record whose Retry
      transcribes it. (App info › Force stop works too, but Android then switches the bubble service off until it is
      switched on again.)
- [ ] Hold: red with moving bars; release inserts; slide away turns grey with ✕ and releasing discards.
- [ ] Speak normally, then quietly with the phone at arm's length, then loudly close up: within a second or two the
      bars swing through most of their height each time; stay silent and they settle at the bottom.
- [ ] After the microphone stops, tap the blue bubble to record again. Both texts arrive once and in order.
- [ ] Repeat with a hold. Discard the second recording and check the first still arrives.
- [ ] Start the second recording in another field. The earlier text must stay out of that field.
- [ ] With automatic and manual Realtime Agent 3.7, pause mid-sentence. Check the final words and restore the previous model.
- [ ] Speak "new line", "period", "scratch that", "number one … number two …": applied correctly.
- [ ] With either cleanup key alone, request Formal cleanup. Check that History shows the available model after an accepted edit.
- [ ] With neither cleanup key, request Formal cleanup. Local formatting applies and the bubble shows an amber ring.
- [ ] Dictate “Use the smaller room on Tuesday. Sorry, I mean the larger room on Tuesday. Keep the smaller room on Wednesday.” Check both choices.
- [ ] With fast cleanup enabled, try a simple Casual reply. Check History for local handling when eligible.
- [ ] Speak a quantity, a correction, a date and a negation. Check the final meaning and units.
- [ ] Dictate “first, read the draft, second, check spelling” after existing text. Check the list starts on a new line.
- [ ] Mid-dictation, `adb shell am broadcast -n com.thomaswcode.dictationapp/.debug.DebugReceiver -a com.thomaswcode.dictationapp.debug.FAULT_STREAM --ei seconds 5`: the bubble turns amber and keeps recording, turns red again within a few seconds, and the whole dictation (including what was said while amber) is inserted.
- [ ] The same with `--ei seconds 60`, finishing while amber: "Network dropped" toast, the dictation is in History as Failed with audio, and within about a minute of the outage ending its text is on the clipboard ("Saved dictation transcribed").
- [ ] Dictate a prompt for an AI into the Claude app ("give me a list of ways to revise for an exam"): your words go in, cleaned, never a reply or a refusal.
- [ ] Nothing said: bubble shakes, no record.
- [ ] Dictating for over the limit (set 1 minute): stops with a toast and inserts.
- [ ] Move to an app with matching writing settings. Check delivery uses its insertion method.
- [ ] Move to an app with a different tone. Check the clipboard warning and confirm the field is unchanged.
- [ ] In a slow editor, check an unverified write leaves a clipboard copy without a second paste.
- [ ] Wi-Fi off mid-dictation: "Network error" toast, Failed record with audio; Retry in History copies the text.
- [ ] Start a Retry, leave History, and tap the bubble in a text field: it shakes (busy) until the Retry's toast.
- [ ] Start a Retry, then delete that dictation (or Delete all history): no "Retry complete" toast, nothing copied.
- [ ] Revoke the microphone permission: tapping the bubble opens the app and asks for it.

## Dictation for another app

- [ ] Decrastination's chat mic opens the pill over the dimmed chat, already listening; the words show as heard.
- [ ] ✓ appends the text to the unsent draft. ✕ and Back discard it. The pill has no Shorten button.
- [ ] The bubble stays hidden throughout; History has the dictation under Decrastination.
- [ ] Home while it records: the dictation finishes and the text is in the chat on return.

## Apps

| Target | Expect |
|---|---|
| Google Messages / Samsung Messages | Default style, typed directly |
| WhatsApp | Default style, typed directly; add a WhatsApp rule (e.g. Casual) and check it applies. Into the empty chat box and the empty search bar, only the dictation appears (no "Message" or "Ask Meta AI or Search"); a second dictation into the chat box follows after one space. Re-test after 2026-09-26: `DUMP_FOCUS` on the empty chat box should show `platformEmpty=true` or `provenEmpty=true`; if "Message" appears in front, send that line |
| A Flutter app's text field holding a short draft | The draft is kept, the dictation follows it, and an "Inserted and copied" toast appears |
| Gmail and Outlook, new email: Subject, then the body above the signature | The bubble appears in both fields; the Subject gets the dictation; the body gets it at the cursor with the signature (and its formatting) intact; a second dictation joins after one space |
| A web page's input, keyboard closed before ✓ | "Copied to clipboard: The field lost focus", never reported as inserted |
| Gmail compose | Default style; with a Gmail rule set to Paste, signature formatting is kept |
| Chrome: Gmail web, Google Docs web, a plain textarea | Pasted (web content); a website rule, if added, applies |
| Chrome address bar | Bubble shows; text goes into the omnibox; a website rule does not apply while typing there |
| Chrome with a mail.google.com rule, page scrolled so the bar is hidden | The rule still applies (the address is remembered for three minutes); in another tab after that, it does not |
| Samsung Notes / Google Keep | Default style |
| Termux | Default style (add a rule with cleanup None for raw text) |
| DictationApp's own "Try it" field | Works |

## Audio

- [ ] Bluetooth headset connected, microphone "Default": the Audio test says it is recording from the phone
      microphone, and a dictation uses the phone's microphone.
- [ ] Bluetooth headset chosen: the Audio test switches to "Bluetooth headset (…)" within a second or two; with the
      headset unable to connect, a toast says the phone's microphone is recording.
- [ ] Wired or USB headset chosen: the test records from it.

## History and settings

- [ ] Search finds by prefix ("isoni" finds "isoniazid") and by app name.
- [ ] Play, Copy, Insert (returns to the previous app and types there, with the same toasts as a dictation; with no
      field focused, "Copied to clipboard"), Undo AI edit, Delete.
- [ ] Copy a dictation that was added after existing text (History shows its joining space) and paste it into an
      empty field: no space at the front.
- [ ] Correct last dictation proposes changed words; adding them stars them in the dictionary. After a long
      dictation, one fix is still found; changes spread over the whole text give the "too far apart" message.
- [ ] Try a Casual WhatsApp rule. Check “by the way” becomes “btw”. Turn acronyms off and check again.
- [ ] Preview short words and omission of the last full stop. Check “probably tomorrow.” becomes “prob tmrw”.
- [ ] Save a correction using **Remember corrections**. Override it in an app and then a website. Edit and remove it.
- [ ] Export synthetic terms, corrections and rules. Verify the JSON excludes credentials, usage counts and History.
- [ ] Import a Windows profile. Check the counts, cancel once, then confirm. Check website rules and skipped process targets.
- [ ] Open a transcript without audio. Try **Clean again**, **Shorten** and **Copy preview**. Check the record stays unchanged.
- [ ] Change an app rule after dictating. After a restart, check History edits use the saved rule and current global corrections.
- [ ] **Test keys** checks the draft primary and eligible fallback models in order.
- [ ] Type "en, de" into Language codes: saved on Done or on leaving the screen, not letter by letter.
- [ ] Retention 24 hours on audio removes older WAVs (check the record loses Play).
- [ ] Delete all history empties the list.
- [ ] Reboot the phone: the bubble works again without opening the app.
