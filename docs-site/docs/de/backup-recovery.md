# Backup und Wiederherstellung

## Was gesichert wird

Ein Backup enthaelt die Plattform-Datenbank (Mandanten, Benutzer, Pipelines, Konnektoren, Secrets, Metadatenobjekte,
Audit-Events), die Pipeline-Daten (Messwerte und weitere von Pipelines geschriebene Tabellen) und die Dashboards,
die Benutzer angelegt haben. Nicht enthalten sind der Schluessel und die Passwoerter der Installation: Bewahren Sie
`docker/.env` und `secrets/keys/` getrennt auf.

Systemadministratoren erstellen, planen und spielen Sicherungen unter **System** ein. Einrichtung des Ziels,
Wiederherstellung auf einem neuen Server und Aktualisierung: siehe die Seite *Backup and Restore* im Entwicklerbereich.

## Restore-Drill

1. Dieselbe Version auf einem anderen Rechner installieren, mit demselben Schlüssel (`connector-config.key`) und demselben Sicherungsziel.
2. Die neueste Sicherung unter **System** wiederherstellen.
3. Anmelden und eine Pipeline Ende-zu-Ende ausführen.
4. Wiederherstellungsdauer gegen das Recovery-Time-Objective messen und dokumentieren.

## Status

Mit Docker Compose verifiziert. **Nicht** auf Kubernetes verifiziert.
