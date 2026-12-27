#!/usr/bin/env sh
set -eu
cd "$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
(cd frontend && npm ci --legacy-peer-deps && npm run build)
sh ./gradlew clean test bootJar --no-daemon
mkdir -p build/distribution/WebChat/config
cp build/libs/WebChat.jar start.sh start.ps1 start.cmd README.md VALIDATION.md build/distribution/WebChat/
cp config/application.example.yml build/distribution/WebChat/config/
chmod +x build/distribution/WebChat/start.sh
(cd build/distribution && tar -czf ../WebChat-1.0.1.tar.gz WebChat)
echo '发布包：build/WebChat-1.0.1.tar.gz'
