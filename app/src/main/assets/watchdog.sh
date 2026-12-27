ADBLIVE_SCRIPT_VERSION=6
set -f

if [ "$1" != "manual" ] && [ "$1" != "apply-once" ] && [ "$1" != "write-pending" ] && [ "$1" != "rollback-once" ] && [ "$1" != "clear-allow" ] && [ "$(cat /data/adb/adblive_boot_enabled 2>/dev/null)" = "0" ]; then
    log -t adblive_guard "boot auto-start disabled, exiting"
    exit 0
fi

app_gone() {
    if [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ]; then
        return 1
    fi
    for _ in 1 2 3; do
        if pm path com.adblive.app >/dev/null 2>&1; then
            return 1
        fi
        sleep 2
    done
    return 0
}

ALLOW_FILE=/data/adb/adblive_allow_sources
ALLOW_PREV=/data/adb/adblive_allow_sources.prev
ALLOW_PENDING=/data/adb/adblive_allow_pending
ALLOW_ROLLBACK_SECONDS=60
ALLOW_CHAIN=adblive_src
ALLOW_STATE=/data/local/tmp/adblive_allow.applied
ALLOW_STATUS=/data/local/tmp/adblive_allow.status
ALLOW_LOCK=/data/local/tmp/adblive_allow.lock
ALLOW_POLICY=3
ALLOW_SYNC_OK=1

read_guard_port() {
    P=$(cat /data/adb/adblive_guard_port 2>/dev/null)
    [ -n "$P" ] || P=$(getprop service.adb.tcp.port 2>/dev/null)
    [ -n "$P" ] || P=5555
    echo "$P"
}

allow_lock_acquire() {
    i=0
    while ! mkdir "$ALLOW_LOCK" 2>/dev/null; do
        OWNER=$(cat "$ALLOW_LOCK/pid" 2>/dev/null)
        if [ -z "$OWNER" ]; then
            sleep 0.2
            OWNER=$(cat "$ALLOW_LOCK/pid" 2>/dev/null)
            if [ -z "$OWNER" ]; then
                rm -rf "$ALLOW_LOCK" 2>/dev/null
                continue
            fi
        fi
        if ! kill -0 "$OWNER" 2>/dev/null || ! grep -q '99_adblive_guard\.sh' "/proc/$OWNER/cmdline" 2>/dev/null; then
            rm -rf "$ALLOW_LOCK" 2>/dev/null
            continue
        fi
        i=$((i + 1))
        if [ "$i" -ge 40 ]; then
            return 1
        fi
        sleep 0.1
    done
    echo $$ > "$ALLOW_LOCK/pid" 2>/dev/null
    return 0
}

allow_lock_release() {
    rm -rf "$ALLOW_LOCK" 2>/dev/null
}

write_allow_status() {
    # active partial v4 v4count v6 v6count reason
    TMP="$ALLOW_STATUS.tmp"
    {
        echo "active=$1"
        echo "partial=$2"
        echo "v4=$3"
        echo "v4_count=$4"
        echo "v6=$5"
        echo "v6_count=$6"
        echo "reason=$7"
        echo "port=$ALLOW_STATUS_PORT"
        if [ -f "$ALLOW_PENDING" ]; then echo "pending=1"; else echo "pending=0"; fi
        if [ -f "$ALLOW_FILE" ]; then echo "configured=1"; else echo "configured=0"; fi
    } > "$TMP" 2>/dev/null
    chmod 644 "$TMP" 2>/dev/null
    mv -f "$TMP" "$ALLOW_STATUS" 2>/dev/null
}

check_allow_rollback_unlocked() {
    [ -f "$ALLOW_PENDING" ] || return 0
    START=$(cat "$ALLOW_PENDING" 2>/dev/null)
    case "$START" in ''|*[!0-9]*) START=0 ;; esac
    NOW=$(date +%s 2>/dev/null)
    case "$NOW" in ''|*[!0-9]*) return 0 ;; esac
    if [ "$NOW" -ge $((START + ALLOW_ROLLBACK_SECONDS)) ]; then
        if [ -f "$ALLOW_PREV" ]; then
            mv -f "$ALLOW_PREV" "$ALLOW_FILE"
            log -t adblive_guard "source guard: rollback restored previous allowlist"
        else
            rm -f "$ALLOW_FILE"
            log -t adblive_guard "source guard: rollback removed unconfirmed allowlist"
        fi
        rm -f "$ALLOW_PENDING" "$ALLOW_STATE"
    fi
}

remove_source_guard_unlocked() {
    rm -f "$ALLOW_STATE"
    PORT=$(read_guard_port)
    for BIN in iptables ip6tables; do
        command -v "$BIN" >/dev/null 2>&1 || continue
        for P in 5555 $PORT; do
            while $BIN -w -D INPUT -p tcp --dport "$P" -j "$ALLOW_CHAIN" 2>/dev/null; do :; done
        done
        $BIN -w -F "$ALLOW_CHAIN" 2>/dev/null
        $BIN -w -X "$ALLOW_CHAIN" 2>/dev/null
    done
}

remove_source_guard() {
    if allow_lock_acquire; then
        remove_source_guard_unlocked
        allow_lock_release
    else
        rm -rf "$ALLOW_LOCK" 2>/dev/null
        remove_source_guard_unlocked
    fi
}

# 校验真实规则内容，而不是只看 INPUT 跳转是否存在。
# 期望：恰好一条 INPUT 跳转；链内 lo ACCEPT + COUNT 条来源 ACCEPT + 末尾 DROP。
verify_family_rules() {
    BIN="$1"
    COUNT="$2"
    PORT="$3"
    case "$COUNT" in ''|*[!0-9]*) return 1 ;; esac
    command -v "$BIN" >/dev/null 2>&1 || return 1
    INPUT_RULES=$($BIN -w -S INPUT 2>/dev/null)
    JUMPS=$(printf '%s\n' "$INPUT_RULES" | grep -c -- "-A INPUT .*--dport $PORT -j $ALLOW_CHAIN$")
    [ "$JUMPS" = "1" ] || return 1
    # 跳转必须位于 INPUT 最前（-S 去掉策略行后的第一条），否则前面的 ACCEPT 会让白名单失效
    FIRST_INPUT=$(printf '%s\n' "$INPUT_RULES" | grep '^-A ' | head -n 1)
    case "$FIRST_INPUT" in
        "-A INPUT -p tcp -m tcp --dport $PORT -j $ALLOW_CHAIN") ;;
        "-A INPUT -p tcp --dport $PORT -j $ALLOW_CHAIN") ;;
        *) return 1 ;;
    esac
    RULES=$($BIN -w -S "$ALLOW_CHAIN" 2>/dev/null)
    case "$RULES" in *"-N $ALLOW_CHAIN"*) ;; *) return 1 ;; esac
    TOTAL=$(printf '%s\n' "$RULES" | grep -c '^-A ')
    ACCEPTS=$(printf '%s\n' "$RULES" | grep -c -- '-j ACCEPT$')
    DROPS=$(printf '%s\n' "$RULES" | grep -c -- '-j DROP$')
    LOS=$(printf '%s\n' "$RULES" | grep -c -- '-i lo -j ACCEPT$')
    [ "$TOTAL" = "$((COUNT + 2))" ] || return 1
    [ "$ACCEPTS" = "$((COUNT + 1))" ] || return 1
    [ "$DROPS" = "1" ] || return 1
    [ "$LOS" = "1" ] || return 1
    FIRST=$(printf '%s\n' "$RULES" | sed -n '2p')
    LAST=$(printf '%s\n' "$RULES" | tail -n 1)
    [ "$FIRST" = "-A $ALLOW_CHAIN -i lo -j ACCEPT" ] || return 1
    [ "$LAST" = "-A $ALLOW_CHAIN -j DROP" ] || return 1
    return 0
}

apply_family() {
    BIN="$1"; PORT="$2"; EXPECT="$3"; shift 3
    FAM_COUNT=0
    FAM_SKIPPED=0
    FAM_REASON=ok
    command -v "$BIN" >/dev/null 2>&1 || { FAM_REASON=no_bin; log -t adblive_guard "source guard: $BIN not found"; return 1; }
    $BIN -w -N "$ALLOW_CHAIN" 2>/dev/null
    if ! $BIN -w -S "$ALLOW_CHAIN" >/dev/null 2>&1; then
        FAM_REASON=no_chain
        log -t adblive_guard "source guard: cannot create chain ($BIN)"
        return 1
    fi
    $BIN -w -F "$ALLOW_CHAIN" 2>/dev/null
    if ! $BIN -w -A "$ALLOW_CHAIN" -i lo -j ACCEPT 2>/dev/null; then
        FAM_REASON=no_rules
        while $BIN -w -D INPUT -p tcp --dport "$PORT" -j "$ALLOW_CHAIN" 2>/dev/null; do :; done
        $BIN -w -F "$ALLOW_CHAIN" 2>/dev/null
        log -t adblive_guard "source guard: failed to add loopback rule ($BIN)"
        return 1
    fi
    OK=0
    for SRC in "$@"; do
        if $BIN -w -A "$ALLOW_CHAIN" -s "$SRC" -j ACCEPT 2>/dev/null; then
            OK=$((OK + 1))
        else
            FAM_SKIPPED=$((FAM_SKIPPED + 1))
            log -t adblive_guard "source guard: invalid source $SRC for $BIN, skipped"
        fi
    done
    if [ "$OK" = "0" ] && [ "$EXPECT" != "0" ]; then
        while $BIN -w -D INPUT -p tcp --dport "$PORT" -j "$ALLOW_CHAIN" 2>/dev/null; do :; done
        $BIN -w -F "$ALLOW_CHAIN" 2>/dev/null
        $BIN -w -X "$ALLOW_CHAIN" 2>/dev/null
        FAM_REASON=no_valid
        return 1
    fi
    if ! $BIN -w -A "$ALLOW_CHAIN" -j DROP 2>/dev/null; then
        FAM_REASON=no_rules
        while $BIN -w -D INPUT -p tcp --dport "$PORT" -j "$ALLOW_CHAIN" 2>/dev/null; do :; done
        $BIN -w -F "$ALLOW_CHAIN" 2>/dev/null
        log -t adblive_guard "source guard: failed to add drop rule ($BIN)"
        return 1
    fi
    while $BIN -w -D INPUT -p tcp --dport "$PORT" -j "$ALLOW_CHAIN" 2>/dev/null; do :; done
    if ! $BIN -w -I INPUT 1 -p tcp --dport "$PORT" -j "$ALLOW_CHAIN" 2>/dev/null; then
        FAM_REASON=no_jump
        $BIN -w -F "$ALLOW_CHAIN" 2>/dev/null
        $BIN -w -X "$ALLOW_CHAIN" 2>/dev/null
        log -t adblive_guard "source guard: failed to install INPUT jump ($BIN)"
        return 1
    fi
    FAM_COUNT=$OK
    return 0
}

apply_source_guard_unlocked() {
    PORT="$1"
    ALLOW_STATUS_PORT="$PORT"
    if [ ! -f "$ALLOW_FILE" ]; then
        remove_source_guard_unlocked
        write_allow_status 0 0 0 0 0 0 off
        return
    fi
    V4=""; V6=""; N4=0; N6=0
    for SRC in $(sed 's/#.*//' "$ALLOW_FILE" 2>/dev/null | tr -d '\r' | tr ' \t' '\n' | sed '/^$/d'); do
        case "$SRC" in
            *:*) V6="$V6 $SRC"; N6=$((N6 + 1)) ;;
            *)   V4="$V4 $SRC"; N4=$((N4 + 1)) ;;
        esac
    done
    if [ -z "$V4$V6" ]; then
        remove_source_guard_unlocked
        write_allow_status 0 0 0 0 0 0 empty
        return
    fi
    SIG="$PORT|policy:$ALLOW_POLICY|v4:$V4|v6:$V6"
    if [ -f "$ALLOW_STATE" ] && [ "$(sed -n '1p' "$ALLOW_STATE" 2>/dev/null)" = "$SIG" ]; then
        S4=$(sed -n 's/^V4OK=//p' "$ALLOW_STATE" 2>/dev/null)
        S4C=$(sed -n 's/^V4COUNT=//p' "$ALLOW_STATE" 2>/dev/null)
        S6=$(sed -n 's/^V6OK=//p' "$ALLOW_STATE" 2>/dev/null)
        S6C=$(sed -n 's/^V6COUNT=//p' "$ALLOW_STATE" 2>/dev/null)
        if [ -n "$S4$S6" ]; then
            OK=1
            if [ "$S4" = "1" ]; then
                verify_family_rules iptables "$S4C" "$PORT" || OK=0
            fi
            if [ "$S6" = "1" ]; then
                verify_family_rules ip6tables "$S6C" "$PORT" || OK=0
            fi
            if [ "$OK" = "1" ]; then
                [ -n "$S4" ] || S4=0
                [ -n "$S4C" ] || S4C=0
                [ -n "$S6" ] || S6=0
                [ -n "$S6C" ] || S6C=0
                PARTIAL=0
                if [ "$S4" != "1" ] || [ "$S4C" != "$N4" ]; then PARTIAL=1; fi
                if [ "$S6" != "1" ] || [ "$S6C" != "$N6" ]; then PARTIAL=1; fi
                REASON=ok
                [ "$PARTIAL" = "1" ] && REASON=partial
                write_allow_status 1 "$PARTIAL" "$S4" "$S4C" "$S6" "$S6C" "$REASON"
                return
            fi
        fi
    fi
    R4=0; V4C=0; V4R=ok
    R6=0; V6C=0; V6R=ok
    apply_family iptables "$PORT" "$N4" $V4 && R4=1
    V4C=$FAM_COUNT
    V4R=$FAM_REASON
    [ "$R4" = "1" ] && V4R=ok
    apply_family ip6tables "$PORT" "$N6" $V6 && R6=1
    V6C=$FAM_COUNT
    V6R=$FAM_REASON
    [ "$R6" = "1" ] && V6R=ok
    PARTIAL=0
    if [ "$R4" != "1" ] || [ "$V4C" != "$N4" ]; then PARTIAL=1; fi
    if [ "$R6" != "1" ] || [ "$V6C" != "$N6" ]; then PARTIAL=1; fi
    if [ "$R4" = "1" ] || [ "$R6" = "1" ]; then
        {
            echo "$SIG"
            echo "V4OK=$R4"
            echo "V4COUNT=$V4C"
            echo "V6OK=$R6"
            echo "V6COUNT=$V6C"
        } > "$ALLOW_STATE" 2>/dev/null
        REASON=ok
        [ "$PARTIAL" = "1" ] && REASON=partial
        write_allow_status 1 "$PARTIAL" "$R4" "$V4C" "$R6" "$V6C" "$REASON"
        log -t adblive_guard "source guard active on port $PORT (v4=$R4/$V4C v6=$R6/$V6C partial=$PARTIAL)"
    else
        rm -f "$ALLOW_STATE"
        if [ "$R4" != "1" ] && [ "$V4R" != "ok" ]; then REASON=$V4R
        elif [ "$R6" != "1" ] && [ "$V6R" != "ok" ]; then REASON=$V6R
        else REASON=no_rules; fi
        write_allow_status 0 0 0 0 0 0 "$REASON"
        log -t adblive_guard "source guard: no rule applied on port $PORT ($REASON)"
    fi
}

sync_source_guard() {
    PORT="$1"
    ALLOW_SYNC_OK=1
    if ! allow_lock_acquire; then
        ALLOW_SYNC_OK=0
        log -t adblive_guard "source guard: apply lock busy, will retry"
        return 1
    fi
    check_allow_rollback_unlocked
    apply_source_guard_unlocked "$PORT"
    allow_lock_release
    return 0
}

allow_for_disabled_adb() {
    ALLOW_SYNC_OK=1
    if ! allow_lock_acquire; then
        ALLOW_SYNC_OK=0
        return 1
    fi
    check_allow_rollback_unlocked
    remove_source_guard_unlocked
    ALLOW_STATUS_PORT=$(cat /data/adb/adblive_guard_port 2>/dev/null)
    [ -n "$ALLOW_STATUS_PORT" ] || ALLOW_STATUS_PORT=$(getprop service.adb.tcp.port 2>/dev/null)
    write_allow_status 0 0 0 0 0 0 adb_disabled
    allow_lock_release
    return 0
}

release_fixed_port() {
    OUR_PORT=$(cat /data/adb/adblive_guard_port 2>/dev/null)
    [ -n "$OUR_PORT" ] || return
    CUR=$(getprop service.adb.tcp.port 2>/dev/null)
    [ "$CUR" = "$OUR_PORT" ] || return
    [ "$CUR" = "5555" ] || return
    setprop service.adb.tcp.port 0 2>/dev/null
    stop adbd 2>/dev/null
    start adbd 2>/dev/null
    log -t adblive_guard "released fixed port $OUR_PORT"
}

release_wifi_setting() {
    # 模块（system_server 里的盾）对"盾是否关闭"有 5s 缓存：刚删掉 armed 文件后，
    # 我们自己的 settings 写入仍可能被自己的盾拦掉。所以重试到真写进去为止。
    i=0
    while [ $i -lt 10 ]; do
        [ "$(settings get global adb_wifi_enabled 2>/dev/null)" = "0" ] && return
        settings put global adb_wifi_enabled 0 2>/dev/null
        sleep 2
        i=$((i+1))
    done
    log -t adblive_guard "restored adb_wifi_enabled=0"
}

cleanup_guard() {
    # 清掉旧版本可能留下的 inotifyd 监视进程（只删 PID 文件不杀进程会残留）
    W=$(cat /data/local/tmp/adblive_guard.watch 2>/dev/null)
    [ -n "$W" ] && kill -9 "$W" 2>/dev/null
    pkill -9 -f '[a]dblive_uninstalled' 2>/dev/null
    # 先拆盾：armed 时盾会拦掉非本应用的写入，下面恢复设置会被自己拦
    rm -f /data/system/adblive_shield_armed /data/local/tmp/adblive_shield_armed /data/adb/adblive_shield_armed
    release_fixed_port
    remove_source_guard
    rm -f "$ALLOW_FILE" "$ALLOW_FILE.new" "$ALLOW_PREV" "$ALLOW_PENDING" "$ALLOW_PENDING.tmp" "$ALLOW_STATUS" "$ALLOW_STATUS.tmp" "$ALLOW_STATE"
    rm -rf "$ALLOW_LOCK"
    release_wifi_setting
    rm -f /data/adb/service.d/99_adblive_guard.sh
    rm -f /data/system/adblive_shield_off /data/local/tmp/adblive_shield_off /data/adb/adblive_shield_off
    rm -f /data/local/tmp/adblive_b64.tmp
    rm -f /data/adb/adblive_boot_enabled
    rm -f /data/adb/adblive_guard_port /data/adb/adblive_guard_disabled
    rm -f /data/local/tmp/adblive_guard.pid
    rm -rf /data/local/tmp/adblive_guard.lock
    rm -f /data/adb/adblive_user_disabled_adb
    rm -f /data/local/tmp/adblive_uninstalled.sh /data/local/tmp/adblive_guard.watch
}

guard_alive() {
    p="$1"
    [ -n "$p" ] || return 1
    kill -0 "$p" 2>/dev/null || return 1
    grep -q '99_adblive_guard\.sh' "/proc/$p/cmdline" 2>/dev/null || return 1
    grep -q '^State:[[:space:]]*Z' "/proc/$p/status" 2>/dev/null && return 1
    return 0
}

if [ "$1" != "apply-once" ] && [ "$1" != "write-pending" ] && [ "$1" != "rollback-once" ] && [ "$1" != "clear-allow" ]; then
    LOCKDIR=/data/local/tmp/adblive_guard.lock
    if ! mkdir $LOCKDIR 2>/dev/null; then
        if [ -f $LOCKDIR/pid ] && guard_alive "$(cat $LOCKDIR/pid 2>/dev/null)"; then
            log -t adblive_guard "another instance running, exiting"
            exit 0
        fi
        rm -rf $LOCKDIR 2>/dev/null
        mkdir $LOCKDIR 2>/dev/null || exit 0
    fi
    echo $$ > $LOCKDIR/pid
    trap 'rm -rf $LOCKDIR' EXIT

    if [ -f /data/local/tmp/adblive_guard.pid ]; then
        OLD=$(cat /data/local/tmp/adblive_guard.pid 2>/dev/null)
        if guard_alive "$OLD"; then
            exit 0
        fi
    fi

    echo $$ > /data/local/tmp/adblive_guard.pid
    echo $$ > /sys/fs/cgroup/system/cgroup.procs 2>/dev/null
    echo $$ > /sys/fs/cgroup/cgroup.procs 2>/dev/null
    echo -1000 > /proc/$$/oom_score_adj 2>/dev/null
    renice -n -20 -p $$ >/dev/null 2>&1
fi

# 卸载检测：靠 restore() 里的 app_gone() 轮询（最长 10s）。
# 曾经用 inotifyd 做"事件驱动卸载自毁"，但实测两条都不成立，已移除：
#   1) 从 App 命名空间起的 inotifyd 收不到自己数据目录被删的事件（数据目录是 bind mount）；
#   2) 它是个 root 常驻进程，cleanup_guard() 只删 PID 文件不杀进程，反倒会留下僵尸 inotifyd。
# 旧版本留下的 inotifyd 在这里顺手清掉。

restore() {
    if [ -f /data/adb/adblive_guard_disabled ]; then
        log -t adblive_guard "disabled, exiting"
        remove_source_guard
        rm -f "$ALLOW_FILE" "$ALLOW_FILE.new" "$ALLOW_PREV" "$ALLOW_PENDING" "$ALLOW_PENDING.tmp" "$ALLOW_STATUS" "$ALLOW_STATUS.tmp" "$ALLOW_STATE"
        exit 0
    fi
    if [ -f /data/data/com.adblive.app/files/guard_stop ]; then
        log -t adblive_guard "stop signal found, self-cleanup"
        cleanup_guard
        exit 0
    fi
    if app_gone; then
        log -t adblive_guard "app uninstalled, cleaning up"
        rm -f "$ALLOW_FILE"
        cleanup_guard
        exit 0
    fi
    if [ -f /data/adb/adblive_user_disabled_adb ]; then
        allow_for_disabled_adb
        return
    fi
    PORT=$(getprop service.adb.tcp.port 2>/dev/null)
    [ -f /data/adb/adblive_guard_port ] && PORT=$(cat /data/adb/adblive_guard_port 2>/dev/null)
    [ -z "$PORT" ] && PORT=5555
    sync_source_guard "$PORT"
    if [ "$(settings get global adb_wifi_enabled 2>/dev/null)" != "1" ]; then
        settings put global adb_wifi_enabled 1 2>/dev/null
        log -t adblive_guard "re-enabled adb_wifi_enabled"
    fi
    NEED_RESTART=0
    if ! pidof adbd >/dev/null 2>&1; then
        NEED_RESTART=1
    elif [ "$(getprop service.adb.tcp.port 2>/dev/null)" != "$PORT" ]; then
        setprop service.adb.tcp.port $PORT
        NEED_RESTART=1
    fi
    if [ "$NEED_RESTART" = "1" ]; then
        stop adbd 2>/dev/null
        start adbd 2>/dev/null
        log -t adblive_guard "restarted adbd on port $PORT"
        sleep 3
    fi
}

if [ "$1" = "write-pending" ]; then
    # 原子写入白名单并建立/保留 60 秒租约；全程持有 ALLOW_LOCK，避免与守护回滚/校准交错
    RES=FAIL
    if allow_lock_acquire; then
        B64="$2"
        TMP="$ALLOW_FILE.new"
        if [ -n "$B64" ]; then
            FRESH=0
            BACKED=0
            if [ ! -f "$ALLOW_PENDING" ]; then
                if [ -f "$ALLOW_FILE" ]; then
                    if cp -f "$ALLOW_FILE" "$ALLOW_PREV" 2>/dev/null; then
                        BACKED=1
                    fi
                else
                    rm -f "$ALLOW_PREV"
                    BACKED=1
                fi
                [ "$BACKED" = "1" ] && FRESH=1
            fi
            if { [ -f "$ALLOW_PENDING" ] || [ "$FRESH" = "1" ]; } && printf '%s' "$B64" | base64 -d > "$TMP" 2>/dev/null && chmod 644 "$TMP" 2>/dev/null; then
                if [ "$FRESH" = "1" ]; then
                    if date +%s > "$ALLOW_PENDING.tmp" 2>/dev/null && chmod 600 "$ALLOW_PENDING.tmp" 2>/dev/null && mv -f "$ALLOW_PENDING.tmp" "$ALLOW_PENDING" 2>/dev/null; then
                        :
                    else
                        rm -f "$ALLOW_PENDING.tmp"
                    fi
                fi
                if [ -f "$ALLOW_PENDING" ] && mv -f "$TMP" "$ALLOW_FILE" 2>/dev/null; then
                    RES=OK
                fi
            fi
            if [ "$RES" != "OK" ]; then
                rm -f "$TMP" "$ALLOW_PENDING.tmp"
                if [ "$FRESH" = "1" ]; then
                    rm -f "$ALLOW_PENDING"
                    [ "$BACKED" = "1" ] && rm -f "$ALLOW_PREV"
                fi
            fi
        fi
        allow_lock_release
    fi
    echo "$RES"
    [ "$RES" = "OK" ] && exit 0
    exit 1
fi

if [ "$1" = "rollback-once" ]; then
    # 安全回滚：仅在 ALLOW_PENDING 仍存在时恢复上一份/移除未确认配置；pending 已被守护处理则不改文件
    RES=FAIL
    if allow_lock_acquire; then
        if [ -f "$ALLOW_PENDING" ]; then
            if [ -f "$ALLOW_PREV" ]; then
                mv -f "$ALLOW_PREV" "$ALLOW_FILE" 2>/dev/null
                log -t adblive_guard "source guard: rollback restored previous allowlist"
            else
                rm -f "$ALLOW_FILE"
                log -t adblive_guard "source guard: rollback removed unconfirmed allowlist"
            fi
            rm -f "$ALLOW_PENDING" "$ALLOW_STATE"
            RES=ROLLED
        else
            RES=NOPENDING
        fi
        PORT=$(read_guard_port)
        apply_source_guard_unlocked "$PORT"
        allow_lock_release
    fi
    echo "$RES"
    [ "$RES" = "ROLLED" ] && exit 0
    [ "$RES" = "NOPENDING" ] && exit 0
    exit 1
fi

if [ "$1" = "clear-allow" ]; then
    # 关闭来源限制：持锁拆除规则并删除配置，避免与守护校准竞态留下规则
    RES=FAIL
    if allow_lock_acquire; then
        rm -f "$ALLOW_FILE" "$ALLOW_FILE.new" "$ALLOW_PREV" "$ALLOW_PENDING" "$ALLOW_PENDING.tmp" "$ALLOW_STATE"
        PORT=$(read_guard_port)
        ALLOW_STATUS_PORT="$PORT"
        remove_source_guard_unlocked
        write_allow_status 0 0 0 0 0 0 off
        RES=CLEARED
        allow_lock_release
    fi
    echo "$RES"
    [ "$RES" = "CLEARED" ] && exit 0
    exit 1
fi

if [ "$1" = "apply-once" ]; then
    # 只同步来源限制，不执行 restore 里的 app_gone/ADB 启停等副作用
    PORT=$(read_guard_port)
    sync_source_guard "$PORT"
    if [ "$ALLOW_SYNC_OK" != "1" ]; then
        exit 1
    fi
    if [ -f "$ALLOW_FILE" ]; then
        if [ -f "$ALLOW_STATUS" ] && grep -q '^active=1' "$ALLOW_STATUS" 2>/dev/null; then
            echo DONE
            exit 0
        fi
        exit 1
    fi
    echo DONE
    exit 0
fi

while true; do
    restore
    sleep 10
done
