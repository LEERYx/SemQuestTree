#!/bin/bash
# 问义树服务控制脚本：./semquest.sh start 编译并启动（前台，Ctrl+C 停）；./semquest.sh stop 停止服务
PROJ=/Users/code/other/SemQuestTree   # 数据（tables/）、配置与提示词全按项目根相对路径，启动前先切过去

case "$1" in
  start)
    cd "$PROJ" || exit 1
    mkdir -p target/classes && javac -encoding UTF-8 -d target/classes $(find src/main/java -name "*.java") \
      && java -cp target/classes org.example.SemQuestServer
    ;;
  stop)
    pkill -f org.example.SemQuestServer \
      && echo "问义树服务已停止" \
      || echo "没有运行中的问义树服务"
    ;;
  *)
    echo "用法: $0 start|stop（start=编译并启动，stop=停止服务）"
    exit 1
    ;;
esac
