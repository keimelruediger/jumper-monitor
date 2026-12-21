# Jumper Monitor

Web-App (PWA) für OBD-II-Live-Werte, Partikelfilter-Zustand und Fehlercodes am Citroën Jumper.
Verbindet sich per Web Bluetooth mit einem ELM327-Adapter (z. B. Vgate vLinker).

## Aufs Handy
1. Die GitHub-Pages-Adresse in **Chrome auf Android** öffnen.
2. Menü ⋮ → „App installieren“ bzw. „Zum Startbildschirm hinzufügen“.
3. Im Fahrzeug: Zündung an, Bluetooth und Standort am Handy an, in der App „Bluetooth LE verbinden“ und den Vgate wählen.

Läuft nach dem ersten Öffnen auch ohne Internet. iPhone wird nicht unterstützt (kein Web Bluetooth).

## Automatisch starten und verbinden
Die App merkt sich den Adapter nach dem ersten Verbinden und verbindet sich beim Öffnen selbst
(Chrome braucht dafür ggf. das Flag „Web Bluetooth new permissions backend“).
Damit sie beim Motorstart von allein aufgeht: Automations-App wie MacroDroid,
Auslöser „Bluetooth verbunden mit Autoradio“, Aktion „App starten: Jumper Monitor“.

## Aktualisieren
Neue `index.html` hochladen und in `sw.js` die Cache-Version (`jumper-monitor-vN`) um eins erhöhen.
