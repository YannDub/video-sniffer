# Video Sniffer

Télécharge les vidéos HLS (`.m3u8`) de la page en cours :

- **`extension/`** : extension Chrome (Manifest V3). Elle détecte les playlists m3u8 chargées par l'onglet (iframes des lecteurs comprises), capture les en-têtes nécessaires (Referer, Origin, Cookie, User-Agent) et affiche une popup pour choisir la **qualité**, la **langue audio** et les **sous-titres**.
- **`backend/`** : API Spring Boot locale (Java 21+). Elle analyse les playlists, télécharge les segments en parallèle, déchiffre l'AES-128 standard, recolle les segments puis remuxe avec **ffmpeg** (sans ré-encodage).

> Pensé pour un usage personnel sur des contenus que vous avez le droit de télécharger. Les flux protégés par DRM (Widevine, PlayReady, FairPlay / SAMPLE-AES) sont détectés et refusés.

## Prérequis

- Java 21 ou plus récent (le JDK 25 d'IntelliJ convient : `%USERPROFILE%\.jdks\openjdk-25.0.2`)
- Maven n'est pas nécessaire : le projet fournit le Maven Wrapper (`backend/mvnw`, `backend/mvnw.cmd`)
- ffmpeg dans le `PATH` :

```bash
winget install Gyan.FFmpeg
```

  Sinon, renseignez le chemin complet dans `backend/src/main/resources/application.yml` (`app.ffmpeg-path`).

## Installer depuis une release

1. Télécharger `video-sniffer-X.Y.Z.zip` depuis la page [Releases](https://github.com/YannDub/video-sniffer/releases) et le décompresser.
2. Installer Java 21+ et ffmpeg (voir Prérequis).
3. Lancer `start.bat` (Windows) ou `./start.sh` (Linux/macOS). Les options Spring Boot passent en argument, ex. `start.bat --app.ffmpeg-path=C:\ffmpeg\bin\ffmpeg.exe`.
4. Charger le dossier `extension/` du zip dans Chrome (voir « Installer l'extension »).

## Lancer le backend

Depuis IntelliJ : ouvrir `backend/pom.xml` puis lancer `VideoSnifferApplication`.

En ligne de commande :

```bash
cd backend && ./mvnw spring-boot:run
```

(`mvnw` / `mvnw.cmd` est le Maven Wrapper : il télécharge Maven si besoin.) Ou après `./mvnw package` :

```bash
java -jar backend/target/video-sniffer-backend-0.1.0.jar
```

Le backend écoute sur `http://127.0.0.1:8765` (local uniquement). Les vidéos sont déposées dans `~/Downloads/VideoSniffer`.

Réglages (`application.yml`) : `output-dir`, `ffmpeg-path`, `parallel-segments` (segments en parallèle, 8 par défaut), `max-concurrent-jobs`, `retries`, `rate-limit-retries` (pauses accordées sur HTTP 429, 10 par défaut), `http-timeout`.

## Packager et publier une version

`./mvnw package` (dans `backend/`) produit dans `backend/target/` :

- `video-sniffer-X.Y.Z.zip` : `video-sniffer.jar`, `start.bat`, `start.sh`, `README.md` et le dossier `extension/` ;
- `video-sniffer-extension-X.Y.Z.zip` : l'extension seule, `manifest.json` à la racine (format du Chrome Web Store).

Le workflow GitHub Actions `.github/workflows/build.yml` compile et teste à chaque push et pull request, et conserve les zips en artefacts. Pour publier une release :

1. Mettre la même version dans `backend/pom.xml` et `extension/manifest.json` (le build échoue sinon).
2. Committer, puis créer et pousser le tag correspondant :

```bash
git tag v0.1.0 && git push origin v0.1.0
```

Le workflow crée alors la release GitHub avec les deux zips en pièces jointes.

## Installer l'extension

1. Ouvrir `chrome://extensions`
2. Activer le **mode développeur**
3. **Charger l'extension non empaquetée** → sélectionner le dossier `extension/`

## Utilisation

1. Ouvrir la page de la vidéo et **lancer la lecture** (c'est à ce moment que le lecteur charge la playlist).
2. Le badge rouge de l'extension indique le nombre de playlists détectées.
3. Cliquer sur l'icône : la popup analyse les flux via le backend et affiche durée, résolution max, format, chiffrement, pistes audio et sous-titres.
4. Choisir la qualité, la langue, éventuellement les sous-titres, le nom et le format (MP4/MKV), puis **Télécharger**.
5. La progression s'affiche dans la section « Téléchargements » (segments, taille, débit) ; « Afficher » ouvre l'explorateur sur le fichier.

Si rien n'est détecté, l'URL m3u8 peut être collée à la main (onglet Réseau des DevTools, filtre `m3u8`).

## API du backend

| Méthode | Route | Rôle |
|---|---|---|
| GET | `/api/health` | État, version de ffmpeg, dossier de sortie |
| POST | `/api/analyze` | `{url, headers}` → qualités, pistes audio, sous-titres, durée, chiffrement ; `type: "DIRECT"` pour un fichier vidéo (taille, codecs) |
| POST | `/api/downloads` | `{title, videoUrl, audioUrl?, subtitleUrl?, subtitleLanguage?, headers, container, type?}` (`type: "DIRECT"` pour un fichier vidéo) |
| GET | `/api/downloads` | Liste et progression |
| DELETE | `/api/downloads/{id}` | Annule (en cours) ou retire de la liste (terminé) |
| POST | `/api/downloads/{id}/reveal` | Ouvre l'explorateur sur le fichier |

## Fonctionnement du téléchargement

1. Lecture de la playlist média de la qualité choisie (et de celle de la piste audio séparée si besoin).
2. Téléchargement des segments en parallèle avec les en-têtes capturés, avec réessais en cas d'erreur réseau, 5xx ou 429.
3. Déchiffrement AES-128 si `#EXT-X-KEY:METHOD=AES-128` (IV explicite ou numéro de séquence).
4. Recollage dans l'ordre : concaténation binaire pour du MPEG-TS, segment d'init + fragments pour du fMP4.
5. `ffmpeg -i video [-i audio] -c copy` vers MP4 (`+faststart`) ou MKV.
6. Sous-titres WebVTT enregistrés à côté de la vidéo (`nom.fr.vtt`).

### Fichiers vidéo directs (MP4, WebM…)

Certains sites servent le film comme un simple fichier (lecture progressive, réponses `206 Partial Content`).
L'extension les détecte (URL en `.mp4`/`.webm`/… ou type `video/*`, plus de 20 Mo pour écarter les segments HLS).

1. `/api/analyze` lit seulement les 64 premiers octets (`Range: bytes=0-63`) pour distinguer playlist et fichier, puis `ffmpeg -i` donne durée, résolution, codecs et pistes audio.
2. Téléchargement par morceaux de 8 Mo en parallèle (`parallel-segments`), écrits directement à leur place sur le disque ; un seul flux si le serveur refuse les requêtes partielles.
3. `ffmpeg -c copy` vers MP4 (`+faststart`) ou MKV en gardant toutes les pistes audio ; si le remux échoue, le fichier est conservé tel quel.
4. Le dossier de travail est créé dans le dossier de sortie : prévoir environ 2× la taille du film le temps du remux.

## Limites connues

- Flux live non supportés (VOD uniquement).
- Les sous-titres segmentés peuvent être décalés si le serveur utilise `X-TIMESTAMP-MAP` avec un offset.
- Sur HTTP 429, le backend respecte le `Retry-After` du serveur (sinon pauses de 2 s à 60 s), met en pause tous les segments vers ce serveur et divise par deux les requêtes simultanées, qui remontent ensuite progressivement. Si les 429 persistent, baisser `parallel-segments`.
- Si un lien expire (erreur 403), recharger la page de la vidéo pour obtenir des URL fraîches.
- Les lecteurs qui chargent la playlist via un `blob:` ou un service worker ne sont pas détectés : utiliser la saisie manuelle.
