# Impressum and privacy notice: draft (#4)

Working draft, not legal advice. Base: the free generator at <https://datenschutz-generator.de/?l=de> (Impressum: <https://datenschutz-generator.de/impressum/?l=de>). Its free version is for private people and turnover up to €5,000 a year, is German only, and requires its notice with a link back to the generator. The page is in English (`<html lang="en">`), so the notice must also be in English: either the generator's paid English version, or our own translation of the German text (the English sections below cover our additions).

## 1. What to pick in the generator

| Generator step | Choose | Why (repo fact) |
|---|---|---|
| Verantwortlicher | Your name, a postal address where papers can be served (no P.O. box), email | Impressum and Art. 13 GDPR |
| Hosting / Bereitstellung des Onlineangebots | Yes. Provider: netcup GmbH (check the address in your netcup contract), with the AVV accepted in the netcup customer panel | The server is a netcup VPS (`docs/HOSTING.md`) |
| Server-Logfiles / Zugriffsdaten | **No**, replaced by 2.2 below | Caddy writes no access logs (`deploy/Caddyfile` has no `log` directive) |
| Cookies / Speicherung im Endgerät | Only "notwendige" (strictly necessary), no consent banner | The site sets no cookie for visitors; `localStorage` holds three settings only (2.3) |
| Kontakt per E-Mail | Yes | The Impressum email |
| Webanalyse, Reichweitenmessung, Marketing, Social Media, Newsletter, Fonts from third parties | **No** | None of them are used; the fonts are self-hosted (`frontend/css/tokens.css`) |
| Kartendienste | Not in the free version, replaced by 2.4 below | OpenFreeMap |

## 2. Our own sections

### 2.1 Begrenzung der Suchanfragen / Search rate limit

**DE:** Damit einzelne Nutzer den Dienst nicht überlasten, begrenzt der Server die Zahl der Suchen pro Gerät. Dazu wird die IP-Adresse (bei IPv6 nur die ersten 64 Bit) zusammen mit einem Zählerstand ausschließlich im Arbeitsspeicher gehalten, nicht gespeichert und nicht protokolliert. Der Eintrag wird spätestens 200 Sekunden nach der letzten Suche gelöscht. Rechtsgrundlage ist unser berechtigtes Interesse an einem stabilen, für alle nutzbaren Dienst (Art. 6 Abs. 1 lit. f DSGVO).

**EN:** To stop single users from overloading the service, the server limits the number of searches per device. For this, the IP address (for IPv6, only its first 64 bits) is kept together with a counter in memory only; it is not stored on disk and not logged. The entry is deleted at the latest 200 seconds after the last search. Legal basis: our legitimate interest in a stable service that everyone can use (Art. 6(1)(f) GDPR).

### 2.2 Server-Protokolle / Server logs

**DE:** Der Webserver führt keine Zugriffsprotokolle. Die Anwendung protokolliert Betriebsmeldungen (z. B. welcher Bahnhof mit wie vielen Umstiegen gesucht wurde), jedoch keine IP-Adressen oder andere Angaben, die Sie identifizieren. Diese Protokolle werden nach 14 Tagen gelöscht.

**EN:** The web server keeps no access logs. The application logs operating messages (for example which station was searched with how many transfers), but no IP addresses or other details that identify you. These logs are deleted after 14 days.

### 2.3 Speicherung im Browser / Storage in your browser

**DE:** Die Seite setzt keine Cookies. Im lokalen Speicher Ihres Browsers (`localStorage`) werden nur gespeichert: das gewählte Farbschema, ob der Einführungshinweis geschlossen wurde, und welche Version der Fahrplandaten Ihr Browser bereits geladen hat. Diese Angaben verlassen Ihr Gerät nicht und sind für die von Ihnen gewünschte Funktion unbedingt erforderlich (§ 25 Abs. 2 Nr. 2 TDDDG). Sie können sie jederzeit über die Browsereinstellungen löschen.

**EN:** The site sets no cookies. Your browser's local storage (`localStorage`) holds only: the colour scheme you chose, whether you closed the intro hint, and which version of the timetable data your browser has already loaded. These never leave your device and are strictly necessary for the function you asked for (§ 25(2) no. 2 TDDDG). You can delete them at any time in your browser settings.

### 2.4 Kartendarstellung / Map display (OpenFreeMap)

**DE:** Die Hintergrundkarte wird von OpenFreeMap (<https://openfreemap.org>) geladen. Dabei erhält dieser Anbieter technisch bedingt Ihre IP-Adresse und die Information, welcher Kartenausschnitt abgerufen wurde. Die Bahnstrecken und Ergebnisse kommen von unserem eigenen Server. Rechtsgrundlage ist unser berechtigtes Interesse an einer kostenlosen, ohne Schlüssel nutzbaren Kartengrundlage (Art. 6 Abs. 1 lit. f DSGVO). *[Prüfen: Betreiber, Sitz und Datenschutzhinweise von OpenFreeMap; ob Daten außerhalb der EU verarbeitet werden.]*

**EN:** The background map is loaded from OpenFreeMap (<https://openfreemap.org>). For technical reasons this provider receives your IP address and which part of the map was requested. The rail lines and results come from our own server. Legal basis: our legitimate interest in a free map base that needs no key (Art. 6(1)(f) GDPR). *[Check: OpenFreeMap's operator, location and privacy notice; whether data is processed outside the EU.]*

## 3. Left out on purpose

- **Admin login, admin cookie and the failed-login log (named in #4):** the proxy refuses `/api/admin` from the internet (`deploy/Caddyfile`, `docs/HOSTING.md` → Admin surface); only the owner reaches it through an SSH tunnel. Visitors never meet them.
- **Crash and feed alert mails:** they go to the owner only and carry no visitor data (IP addresses are removed from the crash mail's log tail, PR #176).

## 4. Open before launch

- [ ] Fill in the generator (section 1), then add sections 2.1–2.4 under its "Hosting" part.
- [ ] Check 2.4's OpenFreeMap facts.
- [ ] English version of the generator text (paid option or own translation).
- [ ] Separate Impressum and privacy notice pages, linked from the About dialog (#4).
