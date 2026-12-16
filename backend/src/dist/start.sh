#!/usr/bin/env sh
# Lance le backend Video Sniffer (http://127.0.0.1:8765).
# Les options Spring Boot peuvent être ajoutées, ex. : ./start.sh --app.ffmpeg-path=/usr/bin/ffmpeg
cd "$(dirname "$0")" || exit 1
if ! command -v java >/dev/null 2>&1; then
    echo "Java 21 ou plus récent est requis : https://adoptium.net" >&2
    exit 1
fi
exec java -jar video-sniffer.jar "$@"
