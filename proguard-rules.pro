# R8 shrinking & obfuscation rules for Oronix API companion APK.
# Manifest components (ApiBridgeSetupActivity, ApiBridgeIpcService,
# ApiBridgeForegroundService, ApiBridgeActionActivity, ApiShareProvider,
# ApiNotifyActionReceiver) are kept automatically via aapt2-generated aapt-rules.pro.

-allowaccessmodification
-repackageclasses ''
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute ApiBridge
