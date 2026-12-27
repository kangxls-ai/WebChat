#!/usr/bin/env sh
set -eu
cd "$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
if [ ! -f config/application.yml ] && [ -z "${CHAT_ADMIN_PASSWORD:-}" ]; then
  cp config/application.example.yml config/application.yml
  echo '已生成 config/application.yml。请修改管理员密码后重新启动。'
  exit 1
fi
exec java -Xms128m -Xmx768m -jar WebChat.jar
