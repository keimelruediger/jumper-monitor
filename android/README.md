# Android-App (Trusted Web Activity)

Kleine Hülle, die https://keimelruediger.github.io/jumper-monitor/ in Chrome öffnet,
mit eigenem Symbol. Inhalte kommen weiter von GitHub Pages; die APK muss für
neue Funktionen nicht neu gebaut werden.

Bauen: Android SDK (platform 34, build-tools 34), dann
`JM_KS=/pfad/jumper-monitor.keystore JM_PW=… gradle assembleRelease`.
Der Signierschlüssel liegt NICHT im Repo (Google Drive, Ordner Jumper-Monitor-APK).
SHA-256 des Zertifikats: BC:36:5F:01:0B:D8:3B:73:A8:C8:EC:9B:85:4A:C5:A9:78:9E:D9:0E:AF:2F:D9:A1:F3:F0:F8:24:31:B3:EA:F7
