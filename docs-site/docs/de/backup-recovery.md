# Backup und Wiederherstellung

## Was gesichert wird

Alle dauerhaften Daten liegen in zwei PostgreSQL-Datenbanken: der Metadaten-Datenbank (Mandanten,
Benutzer, Pipelines, Konnektoren, Secrets, Metadatenobjekte, Audit-Events) und der
Pipeline-Daten-Datenbank (Messwerte und weitere von Pipelines geschriebene Tabellen). Mehr braucht
kein eigenes Backup: Es gibt keinen Dateispeicher (STR-08), und Kafka-/Grafana-Zustand laesst sich
neu aufbauen.

Systemadministratoren erstellen, planen und spielen Sicherungen unter **System** ein. Einrichtung des Ziels,
Wiederherstellung auf einem neuen Server und Aktualisierung: siehe die Seite *Backup and Restore* im Entwicklerbereich.

## Restore-Drill

1. Dieselbe Version auf einem anderen Rechner installieren, mit demselben Schlüssel (`connector-config.key`) und demselben Sicherungsziel.
2. Die neueste Sicherung unter **System** wiederherstellen.
3. Anmelden und eine Pipeline Ende-zu-Ende ausführen.
4. Wiederherstellungsdauer gegen das Recovery-Time-Objective messen und dokumentieren.

## Status

Mit Docker Compose verifiziert. **Nicht** auf Kubernetes verifiziert.
