#!/bin/sh
#
# 此脚本是 Gradle 构建工具的 Unix/Linux/macOS 启动包装脚本。
# 作用：自动定位 Java 运行环境，加载本地 gradle-wrapper.jar，
#       将所有命令行参数转发给 Gradle，无需预先安装 Gradle。
# 在 Windows 上请改用 gradlew.bat，本脚本不适用于 Windows 系统。
#

APP_NAME="Gradle"
APP_BASE_NAME=$(basename "$0")

# 错误退出辅助函数：打印错误信息后以非零状态码终止脚本。
# 必须在任何 die 调用之前定义，否则 shell 会报"command not found"并静默跳过。
die() {
    echo
    echo "ERROR: $*"
    echo
    exit 1
}

# 解析脚本真实所在目录，正确处理符号链接（symlink）。
# 若不解析符号链接，当脚本通过软链调用时 APP_HOME 会指向链接所在目录而非 JAR 实际目录。
PRG="$0"
while [ -h "$PRG" ] ; do
    PRG_LS=$(ls -ld "$PRG")
    PRG_LINK=$(expr "$PRG_LS" : '.*-> \(.*\)$')
    if expr "$PRG_LINK" : '/.*' > /dev/null; then
        PRG="$PRG_LINK"
    else
        PRG=$(dirname "$PRG")"/$PRG_LINK"
    fi
done
SAVED_PWD=$(pwd)
cd "$(dirname "$PRG")" > /dev/null 2>&1 || die "无法切换到脚本所在目录"
APP_HOME=$(pwd -P)
cd "$SAVED_PWD" > /dev/null 2>&1 || true

# 确定 Java 可执行文件路径。
if [ -n "$JAVA_HOME" ] ; then
    JAVACMD="$JAVA_HOME/bin/java"
    if [ ! -x "$JAVACMD" ] ; then
        die "JAVA_HOME 指向了无效目录: $JAVA_HOME"
    fi
else
    JAVACMD="java"
    which java > /dev/null 2>&1 || die "未设置 JAVA_HOME 且 PATH 中找不到 java 命令，请安装 JDK 并配置环境变量"
fi

# 确认 wrapper JAR 存在，防止首次检出时遗漏文件导致难以诊断的错误。
GRADLE_WRAPPER_JAR="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"
if [ ! -f "$GRADLE_WRAPPER_JAR" ] ; then
    die "找不到 Gradle wrapper JAR: $GRADLE_WRAPPER_JAR"
fi

# 启动 Gradle，通过 GRADLE_OPTS 环境变量可向 JVM 传入额外参数（如 -Xmx512m）。
exec "$JAVACMD" $GRADLE_OPTS \
    -classpath "$GRADLE_WRAPPER_JAR" \
    org.gradle.wrapper.GradleWrapperMain "$@"
