# AbsBackup

AbsBackup 是 Minecraft Java Edition 26.4.1 的 Fabric 备份模组。它参考了 [ChronoVault Backup](https://modrinth.com/mod/chronovault-backup) 的区块快照与在线选区恢复，用游戏内面板管理单人存档和服务器备份。

## 安装

使用 Minecraft Java Edition 26.4.1、Java 25、Fabric Loader 0.20.1 和 Fabric API `0.170.1+26.4.1`。将 AbsBackup JAR 和 Fabric API 放入 `mods`。管理远程服务器时，两端都需安装 AbsBackup。服务器也可单独安装并使用控制台命令。[下载正式版](https://github.com/Johnson-Tang2019/AbsBackup/releases/latest)

从旧版本原地升级时，沿用游戏目录、世界路径和 `absbackup/`，并保留世界目录下的 `.absbackup-id`。热回档要求区块数据版本与当前游戏一致。旧版快照可生成冷回档副本，由 Minecraft 在打开副本时升级数据。

## 整档备份与导出

进入世界按 **F8**，在备份列表或区块地图点击 **整档备份**。即使地图上已有选区，也会备份整个存档。要备份关闭的存档，在主菜单选择 **本机备份 → 离线存档**，选中存档并确认。

在列表中选择整档备份，点击 **导出 ZIP**。单人世界的 ZIP 位于本机游戏目录，远程服务器的 ZIP 位于服务器目录。路径为 `absbackup/exports/world-<快照UUID>.zip`。重复导出同一快照会复用内容一致的文件。删除快照后，独立导出的 ZIP 仍可使用。

ZIP 根目录包含 `level.dat`、已保存的各维度、玩家数据、进度、统计、数据包和模组写入存档目录的文件。运行锁 `session.lock` 和备份标识 `.absbackup-id` 会自动排除。手动恢复单人存档时，把 ZIP 解压到一个新的 `saves/<存档名>/` 文件夹，确保 `level.dat` 直接在该文件夹内。

## 游戏内操作

AbsBackup 界面跟随 Minecraft 客户端的语言设置。在客户端的语言菜单选择简体中文后，备份面板、区块地图和回档提示会显示中文。

| 操作 | 方法 |
| --- | --- |
| 备份服务端或单人世界 | 按 **F8** 打开面板，点击 **整档备份** |
| 框选区块 | 切换到 **区块地图**，左键拖动框选，右键拖动或方向键平移，滚轮缩放。输入区块 X Z 可以跳到远处 |
| 备份选区 | 确认维度和区块范围，点 **备份选区**。每次可选 1 至 64 个区块 |
| 查看快照 | 在备份列表选择一条，可查看时间、类型、维度、区块范围、记录数量和大小。区块快照可在地图上定位 |
| 回档整个区块快照 | 从备份列表选择区块快照，点 **热回档** 或 **冷回档副本** |
| 从快照恢复部分区块 | 从列表选择区块或完整世界快照，切换地图，框出目标范围后点 **热回档** 或 **冷回档副本** |
| 备份客户端 | 主菜单或备份面板点 **本机备份** → **备份客户端** |
| 备份关闭的单人世界 | 主菜单点 **本机备份** → **离线存档**，选择一个存档并确认 |

单人存档拥有者可以使用面板，服务端要求管理员权限等级至少为 2。地图从当前世界读取已生成地形。灰色格子代表暂时没有地形数据。选区内尚未生成的区块会跳过，备份结果显示实际保存数量。手动指定回档子选区时，快照必须覆盖选区内的每一个区块。

## 恢复范围

- **热回档**在线恢复地形、生物群系、箱子等方块实体、方块和流体的预定刻，并同步光照及客户端区块。操作前会保存回退快照，将选区内的玩家移到安全位置。玩家物品栏和普通实体沿用当前世界状态。区块数据版本不同、光照变化过多或缺少安全落脚点时，可用冷回档副本恢复。
- **选区冷回档**以当前世界为底稿生成一个独立副本，把快照里的地形、实体和兴趣点写入指定区块。副本中选区外保留生成副本时的世界状态。
- **完整世界冷回档**解压整个世界快照，包含该时点的各维度、玩家数据和世界配置。单人副本可从原版世界列表打开。专用服副本位于游戏目录下的 `absbackup/recovered/`，可在停服后将 `server.properties` 中的 `level-name` 指向副本再启动。
- **客户端配置备份**保存 `options.txt`、`optionsof.txt`、`servers.dat`、`hotbar.nbt`、`config/`、`resourcepacks/` 和 `shaderpacks/` 中存在的内容。解压副本写入 `absbackup/client-recovered/`。退出游戏后可从副本取回所需文件。

备份集中存放于游戏目录下的 `absbackup/`。世界备份以存档身份隔离。区块快照按内容散列复用存储对象，完整存档和客户端备份使用 ZIP。备份从 Minecraft 的已刷盘数据读取。完整世界归档会先复制一致的存档，再异步压缩。

## 服务端命令

```text
/absbackup backup [备注]
/absbackup export <整档快照UUID>
/absbackup region <区块x1> <区块z1> <区块x2> <区块z2> [备注]
/absbackup list [页码]
/absbackup info <快照UUID>
/absbackup hot <快照UUID> confirm
/absbackup hot <快照UUID> <区块x1> <区块z1> <区块x2> <区块z2> confirm
/absbackup cold <快照UUID> [区块x1 区块z1 区块x2 区块z2]
/absbackup delete <快照UUID> confirm
```

带坐标的命令使用执行者所在维度。控制台默认主世界，可用 `execute in minecraft:the_nether run absbackup region …` 指定其他维度。

## 构建与本地测试

```powershell
.\gradlew.bat build
.\gradlew.bat runClientGameTest -PminecraftEula=true
```

构建产物位于 `build/libs/`。游戏测试在 `build/run/clientGameTest-26.4.1/` 启动本地客户端、专用服和单人实例。测试附带由 26.3 版 AbsBackup 生成的区块快照和完整世界 ZIP，供升级回归使用。已接受 Minecraft EULA 时，可用上面的参数为临时测试服写入对应设置。
