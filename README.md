# WebChat · 内网聊天工具

Java 21 / Spring Boot 3.5.16 / Vue 3 / H2。按单服务器、50人在线、单群最多50人设计。

源码仓库：[kangxls-ai/WebChat](https://github.com/kangxls-ai/WebChat)。当前版本：1.0.1。

## 功能

- 文字、可点击的网址、多个文件顺序发送；文件单个默认最大1 GiB（界面显示1 GB）。上传进度、失败重试、浏览器下载及HTTP Range下载。
- 管理员创建用户、重置密码、禁用与启用账号；管理员账号和密码来自外置配置，每次启动同步生效。
- 用户按用户名搜索并申请好友，对方确认后建立私聊。
- 用户建群并邀请好友；群主邀请、移出成员，普通群成员可以退出。群主不能退出自己的群。
- 群消息向所有当前成员提供；后来入群者只能看入群后的消息和附件，移出后立即失去访问权限。
- 同一账号可同时登录多个浏览器或设备，每个账号最多8个实时连接。消息通过WebSocket更新通知和HTTP分页补取实现同步；网络断开会自动重连。
- 管理员可在网页检索所有私聊、群聊并分页查看正文和下载附件。此功能拥有明确的管理员权限入口。
- 中文响应式网页，无CDN、外部字体、在线资源或第三方网址预览服务；运行时可完全断网。

## 直接部署

1. 将发布包解压到可写目录，安装Java 21，确认 `java -version` 正常。
2. 将 `config/application.example.yml` 复制为 `config/application.yml`，修改 `chat.admin-username` 与 `chat.admin-password`。密码至少8位，示例占位密码无法启动。
3. Windows双击 `start.cmd`，或执行 `powershell -ExecutionPolicy Bypass -File .\start.ps1`。macOS/Linux执行 `sh start.sh`。
4. 浏览器访问 `http://服务器IP:8080`；登录管理员，点击左侧盾牌进入账号管理并创建用户。
5. 用户登录后通过“＋ → 添加好友”申请好友，再私聊或建群。

启动脚本固定工作目录，保证相对数据路径稳定。也可在程序目录执行：

```sh
java -Xms128m -Xmx768m -jar WebChat.jar
```

Spring Boot自动加载程序目录下的 `config/application.yml`。管理员密码也可通过 `CHAT_ADMIN_PASSWORD` 环境变量设置；外置配置中若已设置具体密码，该配置优先生效。管理员用户名环境变量为 `CHAT_ADMIN_USERNAME`。修改配置后重启生效。

macOS/Linux首次直接运行脚本可先执行 `chmod +x start.sh`。系统服务可通过Windows服务包装器、systemd或launchd运行相同命令，工作目录必须指向解压目录。仅需要JRE/JDK 21，无需Node、Gradle、独立数据库或反向代理。

## 外置配置

```yaml
server:
  address: 0.0.0.0
  port: 8080
chat:
  admin-username: admin
  admin-password: '请替换为你自己的密码'
  database-path: ./data/database/chat
  history-dir: ./data/histories
  upload-dir: ./data/uploads
  temp-dir: ./data/temp
  history-max-bytes: 10485760
  max-upload-bytes: 1073741824
  max-parallel-uploads: 4
  max-group-members: 50
  force-history-writes: false
```

Windows绝对路径使用 `D:/chat-data/uploads`；macOS/Linux可用 `/srv/webchat/uploads`。各目录必须可写。数据库、聊天记录和附件目录彼此分开，上传临时目录也应使用独立目录。修改数据目录前停机搬迁对应旧数据；直接改为空目录不会自动搬迁。

如需提高单文件上限，还需同步调整Spring的multipart限制，`max-request-size`应稍大于文件限制：

```yaml
spring:
  servlet:
    multipart:
      max-file-size: 2GB
      max-request-size: 2049MB
```

附件永久保留，不进行自动过期清理。Servlet容器清理每个上传请求的临时文件；异常关机留下的上传临时文件可以在停机时清理。`upload-dir`是已发送附件，删除会使聊天中的附件无法下载。文件重试是重新上传，当前版本不提供上传断点续传。

服务端附件使用UUID避免同名覆盖，保留原始后缀及大小写，例如 `文件UUID.JPG`、`文件UUID.tar.gz`。无后缀文件不添加后缀。下载仍使用原始文件名；旧版本已保存的 `.bin` 文件继续按数据库中的路径正常下载，无需迁移。

## Markdown记录与一致性

```text
data/
  database/chat.mv.db
  histories/private/<会话UUID>/000001.md
  histories/private/<会话UUID>/000002.md
  histories/group/<群UUID>/000001.md
  uploads/<附件UUID>.<原后缀>
  temp/
```

每条记录包含可直接阅读的时间、发送者、文本或附件描述，以及明文JSON元数据注释。注释记录消息ID、序号和正文，便于精确重建索引；正文中的HTML不会在网页执行。以UTF-8实际字节计算，下一条完整记录会使文件超过10 MiB时，先创建新卷。单条记录不会跨文件，最大文本长度16000个字符。

数据库只保存账号、关系、附件描述和消息位置索引；聊天正文从Markdown按位置读取。启动时扫描记录、补建缺失索引并修复末卷尾部未写完的记录。完整记录损坏会停止启动，避免静默丢弃历史。历史很多时启动扫描耗时会随记录总量增加。

写入顺序是：按会话顺序追加Markdown → 提交消息索引及序号 → HTTP确认 → WebSocket通知。客户端用同一 `clientId` 重试不会重复保存。若日志写入后索引失败，服务会暂停后续消息写入，管理员检查磁盘并重启后自动补建索引。附件在这种情况下保留，保证可恢复。

默认 `force-history-writes: false`，写入操作系统缓存即确认，吞吐优先；进程重启可以恢复完整日志，断电或底层存储故障仍可能损失尚未刷入物理磁盘的数据。设为 `true` 会对每条Markdown记录执行强制刷盘，延迟取决于磁盘。H2文件也属于备份范围；Markdown重建的是消息索引，不能单凭记录恢复用户密码、好友关系和群成员信息。

不要在运行时手动编辑、移动或删除Markdown；这会使字节位置索引失效。备份请先正常停机，再整体备份数据库、聊天记录、附件和配置。数据库与历史文件不提供跨系统原子提交，采用日志优先与启动补偿恢复。

## 性能设计和边界

- 面向单实例运行，不可让多个服务进程同时写入同一个数据目录。默认JVM最大堆768 MiB，建议主机至少2核、2 GB内存和本地SSD，按附件量预留磁盘。
- JDBC连接池8、HTTP工作线程上限100、最多4路同时上传。上传解析前限制并发；附件落盘，不整体读入Java堆。
- 会话写入采用128个固定条带锁，同一会话顺序写入，不同会话可并行，锁对象数量固定。
- WebSocket推送只发送“有更新”的通知，短时间内合并重复通知，4个推送线程、256个有界任务槽。慢终端或超载时关闭实时连接，让客户端重连后从持久化记录补取。
- 历史消息默认每页50条、最多100条，通过 `(conversation_id,seq)` 索引和文件字节位置读取。网页提供加载更早消息；未读计数保存在当前浏览器。
- 服务端缓存最近512条消息，避免同群多终端反复打开记录文件。网页处于最新消息位置时保留最近1000条，旧消息可重新分页加载。
- 登录密码使用BCrypt，仅登录或修改密码时计算；请求不重复计算密码哈希。会话使用HttpOnly Cookie，密码变更和禁用会使已有登录失效。
- 内网部署默认HTTP；如跨不可信网络使用，可配置Spring Boot TLS或接入HTTPS反向代理。代理需支持WebSocket和1 GiB请求体，并适当延长上传超时。
- 网页上传失败会保留待发送条目供重试；刷新网页会清除尚未发送成功的内存条目。多端同步的是已保存的聊天消息，不同步草稿或浏览器本地未读状态。

## 从源码构建

需要JDK 21和Node.js 24。Gradle Wrapper固定8.11.1，首次构建需要联网下载依赖。

Windows：

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

macOS/Linux：

```sh
sh build.sh
```

构建脚本安装前端依赖、打包静态资源、运行Java测试，再生成可独立部署的包。Windows输出 `build/WebChat-1.0.1.zip`，macOS/Linux输出 `build/WebChat-1.0.1.tar.gz`。

开发时可运行 `gradlew bootRun`（需先配置管理员密码）；前端在frontend目录执行 `npm ci --legacy-peer-deps`、`npm run dev`，通过Vite本地代理访问后端。

## 验证

执行 `gradlew test`。集成测试覆盖好友确认、私聊/群聊、文件内容与Range下载、非成员和新成员访问隔离、管理员记录查看、重试去重、多终端、密码重置与禁用、Markdown滚动、索引恢复和末尾半写入修复。

另有50个真实HTTP登录和WebSocket连接的并发冒烟测试，同群同时发送50条消息，检查记录完整和所有终端收到更新通知。结果在 `build/reports/load-smoke.txt`，JUnit报告在 `build/reports/tests/test/index.html`。这是本机短时冒烟测试，实际容量需要在部署主机、目标磁盘和实际文件负载下测量。
