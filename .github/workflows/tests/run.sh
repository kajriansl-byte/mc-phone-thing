#!/bin/sh
# Tests the phone and server without Minecraft. Needs JDK 21, Node 22 and a Gson jar: GSON=/path/gson.jar sh tests/run.sh
set -e
cd "$(dirname "$0")/.."
: "${GSON:?set GSON to a gson jar}"
W=$(mktemp -d)
javac -d "$W/classes" -cp "$GSON" src/main/java/dev/minephone/PhoneCore.java tests/CoreTest.java
node tests/mock-ai.js & M=$!
ANTHROPIC_API_KEY=test AI_URL=http://127.0.0.1:18788 DATA_FILE="$W/data.json" HOST=127.0.0.1 PORT=18787 node backend/server.js & S=$!
trap 'kill $S $M' EXIT
sleep 1
java -Djava.awt.headless=true -cp "$W/classes:$GSON" dev.minephone.CoreTest "$W" ws://localhost:18787
echo "Screenshots: $W/shots"
