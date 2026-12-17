# Privacy Policy

This project is an open-source Android keyboard prototype. It is designed for users who bring their own API key and run the app on their own device.

This document describes the default behavior of the app in this repository. If you fork, modify, or distribute it, review and update this policy for your version.

## What The App Can Access

As an Android keyboard, the app may receive text typed through the keyboard and may insert text into the active app.

With microphone permission, the app can record audio while the microphone button is active.

For a dictation that goes to a cloud speech model, recording starts the moment a finger touches Dictate, so the first words are not lost, and never before. The keyboard shows it at once, with Stop and Cancel. If the finger slides off the button instead of lifting on it, the recording is cancelled. After Stop, the microphone stays on for 0.2 seconds, so the last word is not cut off.

Cancelling before the recording has ended deletes the sound on the phone; nothing is sent. Cancel also works after that, until the text is inserted: nothing is inserted, copied or kept in history, but sound or text already sent to your provider cannot be taken back.

## What Is Sent To External Services

The app does not send typed keystrokes to a server for normal keyboard typing.

When a cloud transcription provider is selected, such as OpenAI, Grok / xAI, or Deepgram:

- audio is recorded locally while the microphone is active,
- after recording stops, the audio file is sent to the selected provider's transcription API,
- the returned transcript is used inside the keyboard.

When transcript cleanup is enabled:

- the transcript text is sent to the selected transform provider, such as OpenAI, Grok / xAI, or Claude / Anthropic,
- the returned cleaned text is inserted into the active text field.

To notice when a selected cloud model is retired, the keyboard asks OpenAI and Anthropic about each model you have selected, at most once a day and only when online. The request carries only the model's name and your own API key. If a model no longer exists, or your key can no longer use it, the keyboard switches to that provider's default model and tells you.

When offline Vosk or offline Parakeet transcription is selected:

- the app downloads a local speech model on first use,
- audio is recorded locally while the microphone is active,
- transcription runs on the device after recording stops,
- transcript cleanup may still send text to a cloud transform provider if cleanup is enabled.

If a cloud transcription provider is selected but the phone has no validated internet connection, the app falls back to an installed offline model. It uses offline Parakeet first when available, then offline Vosk. In that case, the recorded audio is not sent to the cloud for transcription.

### Status Report

A phone sends a status report only if you enrolled it with a word lists sync gateway (`sync/`), a server you or someone you trust runs. Nothing else receives it. It holds the app version, the Android version, the user and device name, the state of the word lists, app updates and Chinese engine, and totals for the installed version:

- dictations, update errors, and tidy-ups that were retried or not used,
- for dictations sent to a cloud speech model, how quickly the microphone started: how many recordings fell into each of eight fixed delay ranges, how many started only after the finger had left, the longest delay, how many were the first since the keyboard started, how often the microphone could not be started, and how many were cancelled by sliding off Dictate or by the phone taking the touch away.

It never holds dictated text, audio, sound levels, the app you dictated into, or a list of single dictations with their times.

## API Keys

The app does not include bundled provider API keys.

Users enter their own API keys in the app settings. In the current prototype, keys are stored locally in Android app preferences. This is convenient for development but is not the strongest available storage option.

For a production app, use encrypted preferences or Android Keystore.

## Local Data

Temporary audio files are created in the app cache while processing a recording. The app attempts to delete each temporary audio file after processing.

Offline speech models are stored locally in the app's private files directory.

Settings such as providers, model names, selected preset, prompts, and API keys are stored locally on the device.

The keyboard keeps your last 20 dictations locally (the transcript and the text it inserted) so they can be copied, pasted or retoned from the history panel. It also remembers up to 512 words you chose to keep when dismissing a spelling suggestion. Neither is saved when entering passwords or using an editor that requests no personalized learning. The history panel is hidden in password fields and while the phone is locked.

Your phrase replacements are applied to typed text as well as dictation, but never in password, email, web address or no-suggestion fields. Pressing backspace straight after a replacement restores what you typed.

To offer its Paste chip, the keyboard checks whether the clipboard holds text and when it was copied, without reading the text itself. It reads the clipboard's contents only when you tap Paste, and it never offers or reads the clipboard on the lock screen. Clipboard contents are not saved or sent anywhere.

Emoji browsing and search run entirely on the device. Search queries are not saved or sent to external services. The keyboard saves up to 48 recent emoji picks locally, except when entering passwords or using an editor that requests no personalized learning.

## What This Project Does Not Do

The default app does not:

- include a developer-owned API key,
- collect analytics,
- run an app-owned backend server,
- upload normal typed keystrokes,
- sell user data.

## Important Warning

Keyboard apps are inherently sensitive software. Review the source before installing, especially if you use this project as a base for your own public app.
