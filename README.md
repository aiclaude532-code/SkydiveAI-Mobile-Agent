# Skydive AI Mobile Agent (Android + Gemini API)

An autonomous Android mobile-control assistant powered by your **Gemini API key** and Android's **AccessibilityService**.

## Features
- **Brain Configuration Section**: Paste and save your Gemini API key (`AIza...`) directly inside the app and choose your Gemini model (`gemini-helium` default, `gemini-4-neon`, `gemini-4-hydrogen`, `gemini-3.5-flash-lite`).
- **Full Mobile Control**: Reads active screen UI nodes (`AccessibilityNodeInfo`) and performs taps, swipes, text input, app launches, Back, and Home actions.
- **Voice & Text Commands**: Speak or type what you want the phone to do.
- **Safety Toggle**: Optional confirmation prompt before sensitive actions (payments, sending messages, deleting data).

## How to Build & Run
1. Extract `GeminiMobileAgent.zip`.
2. Open the `GeminiMobileAgent` folder in **Android Studio** (Ladybug or newer).
3. Let Gradle sync, then click **Run** to install on your Android phone (Android 8.0 / API 26+).
4. In the app:
   - Paste your **Gemini API Key** into the **Brain Configuration** card and tap **Save Brain Key**.
   - Tap **Enable Mobile Control (Accessibility)** and turn on **Skydive AI Mobile Control** in Android Settings.
   - Type or speak any command and tap **Run AI**.
