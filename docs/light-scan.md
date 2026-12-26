# 世界光源与空间亮度扫描

生存服管理命令，玩家和控制台均可使用。权限 `quantum.lightscan`，默认仅 OP。一次只运行一个任务，世界须已加载，支持 Tab 补全。

```text
/lightscan scan <世界> [x1 z1 x2 z2 [minY maxY]] [--saved|--lighting] [--all-sources|--hide-invisible]
/lightscan status
/lightscan cancel
```

坐标为方块坐标。矩形的两个角可交换，所有边界包含端点；省略 Y 时扫描世界的完整建筑高度。不写坐标则扫描整个世界的候选区块。开关放在坐标之后，顺序不限，不可重复。

```text
/lightscan scan world -2880 256 -833 2047 --saved --hide-invisible
/lightscan scan world -4736 -320 895 3071 --saved --hide-invisible
/lightscan scan world -8000 -6000 2000 2000 --saved
/lightscan scan world -1000 -1000 1000 1000 --all-sources
/lightscan scan world -100 -100 100 100 60 100 --lighting
```

前两例为生存服主城区（2048×1792）和含外围路网的广域图（5632×3392），均为一方块一像素。它们只是示例，不会改变其他任务的范围。

## 选择数据来源

| 模式 | 候选和读取方式 | 适用场景 |
| --- | --- | --- |
| 默认 | `paper_snapshot`：已保存区块及任务开始时已加载区块的并集，异步加载并复制快照 | 需要包含尚未保存的改动 |
| `--saved` | `moonrise_saved`：只枚举存档位置表，通过 Paper 的 Moonrise I/O 队列低优先级读取区块 NBT，不加载游戏区块，不重算光照 | 大范围光源分布和区块统计，可能看不到尚未保存的改动 |
| `--lighting` | 使用实时快照，额外写入逐方块 `lighting.csv.gz`，与 `--saved` 互斥 | 小范围分析空间亮度。384 格高度的完整区块有 98,304 行，5000×5000 范围最多约 96 亿行 |

两种后端都只从目标维度的 `region/*.mca` 读取位置表来枚举已保存的区块，不自行读取活动存档的数据扇区，也不生成新地形。没有磁盘记录的区块不属于 `--saved` 的候选，不能把这些空白当作无光。区块逐个读取，**不是同一时刻的全世界快照**，开始枚举后新增的区块不保证包含。

`--saved` 针对 Paper 26.4.1 的内部接口和 Starlight 存档，维度目录由 `World.getWorldPath()` 提供。只处理状态为 `full` 的区块（`status` 或旧版 `Status`），检查 `DataVersion`（3218 至当前服务器版本）、Starlight 光照版本（8–11）和请求高度内的区段。新版调色板支持字符串方块 ID 和带属性的状态对象。旧版只转换方块调色板条目的副本，不执行整区块升级，不写回世界。不支持或缺失时在 `metadata.json.skip_reasons` 记录 `unsupported_data_version`、`unsupported_light`、`missing_section`、`not_full` 或 `missing`，不会混入实时快照补齐。升级 Paper 后需重新验证此后端。

## 光源与绘图口径

用方块状态的 `getLightEmission() > 0` 判断光源（快照用 `BlockData`，存档用 `BlockState`）。只统计自身发光的方块，例如火把、岩浆、点亮的红石灯、熔炉、蜡烛。受邻近光源照亮的空气、天空光、实体和客户端动态光源不计入。`emission_sum` 是光源强度之和，不是实际照明覆盖率。

**图像过滤不改变 CSV、光源总数或亮度统计。** 默认 PNG 隐藏岩浆、发光地衣、岩浆块、洞穴藤蔓等常见天然发光材质，保留地下和室内灯具。按材质筛选不能证明方块是谁放的，也可能隐藏人工摆放的同种材质。

- `--hide-invisible`：在默认基础上再隐藏隐形 `LIGHT` 方块，适合观察城区实际灯具和路网，避免成片的隐形照明遮挡建筑。
- `--all-sources`：显示所有材质，和 `--hide-invisible` 互斥。两种开关都可以与任一种数据来源搭配。

`sources.png` 北（负 Z）朝上，东（正 X）朝右。透明表示该像素范围没有成功扫描的区块，深色表示已扫描但没有被绘制的光源；同一像素累加所有绘制光源的 `emission`，到 254 饱和。绘图边界是指定矩形，未指定时取候选区块的外接矩形。最长边不超过 8192 像素，超出时按整数 `blocks_per_pixel` 等比缩小。像素坐标从左上角 `(0,0)` 算起：`px = floor((x - min_x) / blocks_per_pixel)`，`pz = floor((z - min_z) / blocks_per_pixel)`。边界、比例、`filter`、`excluded_materials` 和 `plotted_sources` 见 `metadata.json.source_map`。

## 导出文件

输出目录为 `plugins/QuantumPlugin/light-scans/<UTC时间>-<随机ID>/`（以实际插件数据目录为准）。完成消息和 `status` 会显示路径。CSV 使用 UTF-8，文本字段以双引号转义，保留含逗号的方块状态。`capture_full_time` 是世界 tick 时间，不是 UTC；默认记录快照采集时间，`--saved` 记录区块的 `LastUpdate`。

| 文件 | 用途 |
| --- | --- |
| `sources.png` | 自动生成的俯视 XZ 光源图，单个火把也有明亮色阶；可直接查看，无需中间 RAW 或重新解析 CSV |
| `sources.csv.gz` | 每个光源的世界、XYZ、区块坐标、材质、方块状态、`emission`、所在位置的 `block_light`/`sky_light` 及时间 |
| `chunks.csv` | 每个成功区块的中心、实际扫描边界、扫描方块数、光源数、强度和、最大强度、时间，以及两种亮度的和、最大值和各级数量（`block_light_0`–`15`、`sky_light_0`–`15`）；含零光源区块 |
| `materials.csv` | 按材质汇总光源数量与强度和 |
| `lighting.csv.gz` | 仅 `--lighting` 生成；包含空气及零亮度位置的 XYZ、区块、材质、源强度、两层存储亮度、两层最大值和时间 |
| `metadata.json` | Schema 5：世界及 UUID、UTC 起止时间、范围、状态、`backend`、`output_mode`、候选/成功/跳过区块数、光源总数、绘图参数、耗时、统计口径和错误；未启用逐方块输出时 `lighting_csv` 和 `lighting_definition` 为 `null` |

`block_light` 是传播后的方块光，`sky_light` 是未应用昼夜和天气衰减的原始天空光，均为 0–15。`max_stored_light` 只是两层最大值，不是夜间实际亮度，不能直接用于怪物生成判定。区块平均方块光为 `block_light_sum / scanned_blocks`，零方块光比例为 `block_light_0 / scanned_blocks`，均包含固体方块内部。边缘区块按实际扫描面积或体积归一化；未出现在 `chunks.csv` 中的格子是缺失数据，不是 0。精确坐标或楼层分析可直接按 `sources.csv.gz` 的 XYZ 聚合；需要按空气等材质分析传播亮度时再用 `--lighting`。大表建议用 pandas `chunksize` 分批读取。

## 并发和性能定位

- 实时快照：在主线程用 `getChunkAtAsync(..., false)` 发起加载，取得只读快照后对临时加载的区块请求安全卸载。每批最多 8 个，默认预取下一批，最多两批；`--lighting` 为单批。每 tick 最多发起 16 个请求，不限制先前请求在同一 tick 完成的数量。后台从已复制的快照光照层按 64 位读取一行 16 格；布局或访问不兼容时回退到公共快照 API。
- 存档：最多 32 个在途请求，I/O 回调只交接数据，由 1–4 个 `QO-light-decode-*` 线程并行解码，每线程独立缓存。调色板没有发光状态时不逐格查方块索引；有发光状态时，即使存储的方块光为零仍检查光源。均匀亮度行可整行统计。
- `QO-light-scan` 后台线程负责枚举、协调和按区块顺序提交 CSV、汇总与 PNG，工作线程不并发写同一个输出。gzip 采用流式压缩，逐方块输出按区块分段缓冲。主线程不等待导出。大面积扫描依然占用 CPU、I/O 和内存，建议先小范围采样，避开服务器高负载时段。

查看 `metadata.json.performance` 中的 `elapsed_ms`、`scanned_chunks_per_second`、`discovery_ms` 和 `source_map_write_ms`。实时 `snapshot_stall_ms` 是预取后仍等待快照的时间，包含调度、加载与复制，不能直接等同于磁盘 I/O；结合 `dispatch_queue_mean_ms_per_batch`、`chunk_load_mean_ms_per_request`、`snapshot_copy_mean_ms_per_chunk` 和 `packed_light_chunks` 判读。存档 `saved_read_decode_stall_ms` 是顺序提交时等待下一份读取和解码结果的时间。`scan_and_export_ms` 在快照模式包含计算和提交，在存档模式只计顺序提交阶段。并发请求的延迟存在重叠，不能简单相加。

## 完整性与取消

`metadata.json.status` 为 `running`、`completed`、`cancelled` 或 `failed`。只有 `completed` 且未跳过区块时 `complete=true`，只表示完成本次枚举的候选集合，不保证矩形内所有地形已生成。

`/lightscan cancel`、卸载目标世界或停用插件会请求取消，已提交的完整区块保留，已创建的地图会尝试写出部分 PNG。区域文件头截断、区块坐标或数据格式异常、读取报错、等待单个结果超过 60 秒、写入失败会终止任务。统计前先检查元数据。进程异常退出时可能留下 `running` 或写到一半的文件，此类结果不可视为完整。
