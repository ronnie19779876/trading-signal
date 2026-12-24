# Sourced from the repository root. Pin the Mac/Unix distribution, including offline installs.
tws_verify() {
    local version="$1" file="$2" mode="${3:-jar}" expected digest entry
    case "$version" in
        10.50.02) expected=60d2c96fc3adef5fe25fbfb55d9e599e185a5877394b610dcdc0eda89fb93283 ;;
        *) echo "缺少 TWS API $version 的官方摘要" >&2; return 1 ;;
    esac
    [[ -s "$file" ]] || { echo "缺少文件 $file" >&2; return 1; }
    if [[ "$mode" == app ]]; then
        entry="$(unzip -Z1 "$file" | grep -E '^BOOT-INF/lib/tws-api[^/]*\.jar$')" || return 1
        [[ "$entry" == "BOOT-INF/lib/tws-api-$version.jar" ]] || {
            echo "应用内 TWS API 版本或数量错误" >&2; return 1;
        }
        digest="$(unzip -p "$file" "$entry" | shasum -a 256)" || return 1
    else
        digest="$(shasum -a 256 < "$file")" || return 1
    fi
    [[ "${digest%% *}" == "$expected" ]] || {
        echo "TWS API $version SHA-256 不匹配，停止使用 $file" >&2; return 1;
    }
}
