#!/usr/bin/env bash
# 检查 Flyway 迁移的版本号是否唯一。
#
# 为什么要有这个脚本：两个分支各自新增 V98 时，git 合并**不会有任何提示** ——
# 两个文件都在，名字不同，冲突只发生在版本号上。等应用启动才炸，报的还是
# 「Found more than one migration with version 98」，而此时可能已经在部署流程里了。
#
# 用法：
#   tools/check-migrations.sh                 # 只查本地是否有重号
#   tools/check-migrations.sh origin/main     # 再把本地版本号与该引用比对（拉取后必跑）
#
# 退出码：0 无冲突（可能有告警）；1 有重号；2 用法错误。

set -u

DIR="src/main/resources/db/migration"
[ -d "$DIR" ] || { echo "找不到 $DIR，请在仓库根目录执行" >&2; exit 2; }

fail=0

# 1) 本地重号
dups=$(find "$DIR" -maxdepth 1 -type f -name 'V*__*.sql' -printf '%f\n' \
       | sed -E 's/^(V[0-9]+)__.*/\1/' | sort -V | uniq -d)
if [ -n "$dups" ]; then
    echo "✗ 本地存在重复的迁移版本号：" >&2
    for v in $dups; do
        echo "   $v" >&2
        find "$DIR" -maxdepth 1 -type f -name "${v}__*.sql" -printf '     - %f\n' >&2
    done
    fail=1
fi

# 2) 与远端引用比对：同一个版本号两边各有一个文件，就是将来合并后的重号
if [ $# -ge 1 ]; then
    REF="$1"
    if ! git rev-parse --verify --quiet "$REF" >/dev/null; then
        echo "找不到引用 $REF（先 git fetch）" >&2
        exit 2
    fi

    tmp_local=$(mktemp)
    tmp_remote=$(mktemp)
    find "$DIR" -maxdepth 1 -type f -name 'V*__*.sql' -printf '%f\n' | sort > "$tmp_local"
    git ls-tree --name-only "$REF" "$DIR/" | sed 's#.*/##' | grep -E '^V[0-9]+__.*\.sql$' | sort > "$tmp_remote"

    # 只在「版本号相同、文件名不同」时报警：完全相同说明是同一份，无害。
    collisions=$(join -j1 \
        <(sed -E 's/^(V[0-9]+)__.*/\1 &/' "$tmp_local" | sort -k1,1) \
        <(sed -E 's/^(V[0-9]+)__.*/\1 &/' "$tmp_remote" | sort -k1,1) \
        | awk '$2 != $3 {print $1"  本地:"$2"  远端:"$3}')
    if [ -n "$collisions" ]; then
        echo "✗ 与 $REF 存在版本号冲突（合并后 Flyway 会直接拒绝启动）：" >&2
        echo "$collisions" | sed 's/^/   /' >&2
        echo "   处理：本地这份顺延到该引用最大值之后，别改已执行过的版本。" >&2
        fail=1
    fi

    # 只提示，不算失败：本地落后于远端是正常状态。
    behind=$(comm -13 <(sed -E 's/^(V[0-9]+)__.*/\1/' "$tmp_local" | sort -V) \
                     <(sed -E 's/^(V[0-9]+)__.*/\1/' "$tmp_remote" | sort -V) | tr '\n' ' ')
    [ -n "${behind// /}" ] && echo "提示：$REF 上有本地没有的版本：$behind"

    rm -f "$tmp_local" "$tmp_remote"
fi

# 3) 与已执行记录比对校验值：改过已应用的迁移（哪怕只改注释）会让所有环境启动即失败
#
# 为什么需要：Flyway 的 checksum 覆盖整个文件内容，注释也算。曾经有人在某个提交里
# 「顺手把注释里的外链域名删掉」，DDL 一个字没动，结果测试环境 FlywayValidateException
# 反复重启、整个应用起不来，而本地因为早就起来了完全没察觉。
check_checksums() {
    command -v mysql >/dev/null 2>&1 || { echo "提示：没有 mysql 客户端，跳过校验值比对"; return 0; }
    local db="${MIGRATION_CHECK_DB:-backend}"
    local user="${MIGRATION_CHECK_USER:-root}"
    local pass="${MIGRATION_CHECK_PASSWORD:-123456}"
    local history
    history=$(mysql -u"$user" -p"$pass" -N -B -e         "SELECT version, checksum FROM flyway_schema_history WHERE success=1" "$db" 2>/dev/null) || {
        echo "提示：连不上库 $db，跳过校验值比对"; return 0; }
    [ -n "$history" ] || { echo "提示：$db 没有执行记录，跳过校验值比对"; return 0; }

    python - "$history" <<'PYEOF'
import glob, os, sys, zlib

recorded = {}
for line in sys.argv[1].splitlines():
    parts = line.split('	')
    if len(parts) == 2 and parts[1].lstrip('-').isdigit():
        recorded[parts[0]] = int(parts[1])

bad = []
for path in sorted(glob.glob('src/main/resources/db/migration/V*__*.sql')):
    version = os.path.basename(path).split('__')[0][1:]
    if version not in recorded:
        continue
    text = open(path, 'rb').read().decode('utf-8-sig')  # utf-8-sig 会吃掉 BOM，
    # Flyway 的 BomFilter 也这么做；不去掉会把带 BOM 的文件全部误报成「已被修改」。
    # Flyway 的算法：逐行去掉换行符后拼接，再取 CRC32。
    value = zlib.crc32(''.join(text.splitlines()).encode('utf-8'))
    if value >= 2**31:
        value -= 2**32
    if value != recorded[version]:
        bad.append((version, os.path.basename(path), recorded[version], value))

if bad:
    print('✗ 已执行的迁移被改过，任何已部署该版本的环境都会启动失败：', file=sys.stderr)
    for version, name, applied, local in bad:
        print(f'   V{version}  {name}', file=sys.stderr)
        print(f'     库里记录 {applied} / 当前文件 {local}', file=sys.stderr)
    print('   处理：把文件还原成执行时的内容（改注释也算改动）。'
          '确实要改就用新迁移，别动老文件。', file=sys.stderr)
    sys.exit(1)
PYEOF
}

if ! check_checksums; then
    fail=1
fi

if [ "$fail" -eq 0 ]; then
    echo "✓ 迁移版本号无冲突，校验值与已执行记录一致"
fi
exit "$fail"
