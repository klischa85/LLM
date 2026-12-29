# ProGuard rules for LLMNotes
# Native speech bridge (tinyasr) is called from VoiceAsr via JNI.
-keep class com.klischa.llmnotes.VoiceAsr { *; }
