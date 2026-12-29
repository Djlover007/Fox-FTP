# Fox FTP

FTP-Programm im Fox-Stil für Android 8 und neuer. Design by Mr.Fox.

- FTP, FTPS (auch mit Port 990) und SFTP mit Benutzer und Passwort
- Ordner durchblättern, suchen, sortieren, anlegen, umbenennen, löschen
- Dateien hochladen, auch über „Teilen“ aus Galerie oder Dateimanager
- Dateien und ganze Ordner laden, sie landen in Downloads › Fox FTP
- Warteschlange mit Fortschritt, läuft bei ausgeschaltetem Bildschirm weiter; abgebrochene Downloads gehen an derselben Stelle weiter
- Zugangsdaten liegen verschlüsselt auf dem Handy (Android-Keystore)
- Fragt bei unbekannten Zertifikaten nach und warnt, wenn sich der Server ändert. Das Passwort geht erst danach raus

## Aufbau

| Datei | Aufgabe |
| --- | --- |
| `index.html` | Oberfläche |
| `Remote.java` | FTP, FTPS und SFTP, ohne Android benutzbar |
| `TlsSocket.java` | TLS für FTPS. Benutzt für Daten dieselbe TLS-Sitzung wie für Befehle, das verlangen viele Server |
| `Transfers.java` | Warteschlange zum Hoch- und Herunterladen |
| `TransferService.java` | Android-Dienst mit Fortschritt in der Mitteilung |
| `FtpPlugin.java` | Verbindung zwischen Oberfläche und Android |
| `SecretBox.java` | Verschlüsselter Speicher |
| `UpdatePlugin.java` | Update in der App |

APK baut GitHub Actions bei jedem Push auf `main`, sie liegt unter „Releases“. Signiert wird mit `signing/fox-sign.sh`, sobald das Secret `FOX_SIGN` hinterlegt ist, sonst mit dem öffentlichen Schlüssel.

## Testen

`node test/oberflaeche.js` klickt die Oberfläche mit nachgebautem Server durch. `test/RemoteTest.java` prüft `Remote.java` gegen einen echten Server: `RemoteTest <ftp|ftps|sftp> <Port> <Benutzer> <Passwort> [Ordner des Benutzers]`.
