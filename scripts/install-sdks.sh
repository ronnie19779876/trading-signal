#!/usr/bin/env bash
#
# Installs two artifacts that are not on Maven Central into the local repository (run once after cloning;
# re-run after a version upgrade):
#   1. com.interactivebrokers:tws-api        IBKR TWS API (version from tws-api.version in the root pom);
#                                            its license does not allow redistribution, so the jar is never committed
#   2. org.jdkxx.trader:futu-api-shaded      the Futu SDK with protobuf relocated (version from
#                                            futu-api-shaded.version in the root pom)
#
# Usage: ./scripts/install-sdks.sh            skips what is already installed
#        FORCE=1 ./scripts/install-sdks.sh    forces a reinstall
#        TWS_API_JAR=/path/TwsApi.jar ./scripts/install-sdks.sh   offline: use an already downloaded jar
# The downloaded jar is cached per version (sdk/tws-api/TwsApi-<version>.jar). Until 3.5.2 the cache was a
# single sdk/tws-api/TwsApi.jar that was reused whatever version it held, and an IBJts/ tree left by an
# older zip could supply the jar that find picked up, so a version bump could install the old SDK under
# the new version number (found in the 2026-10-31 review).
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/jdk.sh
source scripts/lib/tws.sh
require_jdk21
MVN="$(mvn_cmd)"

TWS_VER="$(grep -oE '<tws-api.version>[^<]+' pom.xml | sed 's/.*>//')"
FUTU_VER="$(grep -oE '<futu-api-shaded.version>[^<]+' pom.xml | sed 's/.*>//')"
LOCAL_REPO="$("$MVN" -q help:evaluate -Dexpression=settings.localRepository -DforceStdout)"
echo "本地仓库：$LOCAL_REPO"

# ---------- 1. tws-api ----------
TWS_IN_REPO="$LOCAL_REPO/com/interactivebrokers/tws-api/$TWS_VER/tws-api-$TWS_VER.jar"
if [[ -n "${TWS_API_JAR:-}" ]]; then
    tws_verify "$TWS_VER" "$TWS_API_JAR"
fi
if [[ -f "$TWS_IN_REPO" && -z "${FORCE:-}" ]]; then
    echo "检查本地仓库中的 tws-api $TWS_VER"
else
    CACHED="sdk/tws-api/TwsApi-${TWS_VER}.jar"
    JAR="${TWS_API_JAR:-${CACHED}}"
    if [[ ! -f "$JAR" ]]; then
        # Official file name: twsapi_macunix.1050.02.zip (10.50.02 -> 1050.02)
        MM="${TWS_VER%.*}"; PATCH="${TWS_VER##*.}"
        ZIP_NAME="twsapi_macunix.${MM//./}.${PATCH}.zip"
        URL="https://interactivebrokers.github.io/downloads/$ZIP_NAME"
        echo "下载 $URL ..."
        mkdir -p sdk/tws-api
        curl -fL --retry 3 -o "sdk/tws-api/$ZIP_NAME" "$URL" || {
            echo "下载失败。请从 https://interactivebrokers.github.io/ 手工下载并把 TwsApi.jar 放到 ${CACHED}" >&2
            exit 1
        }
        WORK="$(mktemp -d)"
        trap 'rm -rf "$WORK"' EXIT
        unzip -p "sdk/tws-api/$ZIP_NAME" IBJts/API_VersionNum.txt > "$WORK/version"
        [[ "$(tr -d '\r' < "$WORK/version")" == "API_Version=$TWS_VER" ]] || {
            echo "官方包版本声明不匹配" >&2; exit 1;
        }
        unzip -p "sdk/tws-api/$ZIP_NAME" IBJts/source/JavaClient/TwsApi.jar > "$WORK/TwsApi.jar"
        tws_verify "$TWS_VER" "$WORK/TwsApi.jar"
        cp "$WORK/TwsApi.jar" "$CACHED"
        JAR="$CACHED"
    fi
    tws_verify "$TWS_VER" "$JAR"
    echo "安装 tws-api $TWS_VER ← $JAR"
    "$MVN" -q install:install-file -Dfile="$JAR" -DgroupId=com.interactivebrokers -DartifactId=tws-api \
        -Dversion="$TWS_VER" -Dpackaging=jar
fi

tws_verify "$TWS_VER" "$TWS_IN_REPO"

# ---------- 2. futu-api-shaded ----------
FUTU_IN_REPO="$LOCAL_REPO/org/jdkxx/trader/futu-api-shaded/$FUTU_VER/futu-api-shaded-$FUTU_VER.jar"
if [[ -f "$FUTU_IN_REPO" && -z "${FORCE:-}" ]]; then
    echo "futu-api-shaded $FUTU_VER 已在本地仓库，跳过"
else
    echo "构建并安装 futu-api-shaded $FUTU_VER ..."
    "$MVN" -q -f sdk/futu-api-shaded/pom.xml clean install
fi
echo "SDK 就绪"
