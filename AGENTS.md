# QPlugin-Survival2 Guidelines

- **技术栈与基线**：Kotlin + Paper API + KSP 2 + Java 25 Toolchain（`group = "vip.qoriginal"`，`LGPL-3.0-only` 含 `META-INF/licenses/`）。
- **Host 与热更新模块边界**：`sponsor-prefix`、`daily-login`、`combat-feedback`、`text-displays`、`seasonal-events` 为可热替换业务模块（Chambers 不启用）；登录限制、QMod 票据、NMS 与宿主 API 留在常驻 Host，不得破坏 ClassLoader 隔离契约。
- **不可变 `releaseId` 规则**：同一发布 ID 不可覆盖为不同内容；本地存在未提交修改时严禁复用已提交 Git SHA 作为 `releaseId`，须使用独立标识（如 `local-test-001`）。修改 Host/NMS/公共依赖会触发 `RESTART_REQUIRED`。
- **Orin 自动部署**：推送 `main` 分支会触发 Orin `qplugin-ci` 按 webhook `after` SHA 构建并依次部署创造服与生存服；推送前须先完成本地自检，避免把未验证代码直接推上 `main`。
- **验证**：`./gradlew build packageHotRelease -PreleaseId=<id>`、`kotlin scripts/deploy-hot.main.kts --self-test`、`kotlin scripts/orin-trigger.main.kts --self-test`。

## MCSManager 生产服操作指南

- **控制节点**：通过 `ssh -p 66 glowingstone@10.10.0.1` 进入 `satori`。不要假设 MCSManager 的实例 UUID 永久不变；每次操作前在 `/opt/mcsmanager/daemon/data/InstanceConfig/*.json` 中按 `cwd` 查找目标实例。生存服当前目录是 `/opt/server/qo2`，昵称为 `QO2`。
- **守护进程**：MCSManager daemon 默认监听 `127.0.0.1:24444`。需要发送服务器控制台命令时，使用 daemon 的 Socket.IO 协议，不要直接向 Paper PID 写 `/proc`、TTY 或 FIFO。读取 `/opt/mcsmanager/daemon/data/Config/global.json` 的 `key` 仅用于当前 SSH 会话认证，禁止打印、提交或写入日志。
- **协议最小流程**：Socket.IO 连接 `http://127.0.0.1:24444`，先发送事件 `auth`，包体 `{uuid,status,event,data}` 中 `data` 为 daemon `key`；认证成功后发送 `instance/overview` 确认 `instanceUuid`、昵称、`cwd` 和运行状态，再发送 `instance/command`，数据为 `{instanceUuid, command}`。`instance/command` 会自动补换行，命令字符串不要再附加换行。
- **观察与回收**：发送命令后从 `instance/overview` 和 `/opt/mcsmanager/daemon/data/InstanceLog/<instanceUuid>.log` 观察结果；长任务必须定期读取 `/lightscan status`，记录区块进度、耗时和服务器影响。不要把 `kill`、`stop` 或重启当作取消扫描；优先发送 `/lightscan cancel`，再确认任务已经停止。
- **大范围扫描**：开始前先确认世界名、坐标和 Y 范围，明确 5000×5000 是以原点为中心还是指定矩形。优先小范围采样估计吞吐；生产服大范围任务要告知预估区块数、逐方块数据规模、当前进度和取消方式。不得在没有坐标确认时直接启动高成本扫描。LightScan 默认只导出 `sources.csv.gz`、`sources.png`、`chunks.csv` 和 `materials.csv`；只有明确需要逐方块空间亮度时才追加 `--lighting`，不要为常规光源分布任务生成 `lighting.csv.gz`。
- **敏感信息**：命令、日志和报告中不得包含 MCSManager key、Orin token、密码、Cookie、JWT 或其他认证材料；远程操作后只保留实例 UUID、状态和必要的性能数据。
