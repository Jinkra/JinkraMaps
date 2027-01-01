# JinkraMaps

Bingo 地图池：没人时提前生成地图，每局直接换新图。

## 要求

Paper 1.21.4，Java 21 以上，并装有 [BingoReloaded](https://github.com/Steaf23/BingoReloaded) 3.1.0。它要替换 BingoReloaded 内部的换图办法，别的版本不一定能用。

## 说明

BingoReloaded 每局都要现场生成新地图，开局时很卡。装上它以后：

- 全服没人满 60 秒，就在后台提前生成地图，存进地图池，默认备 30 张。任何一个子服有人就暂停，关服后下次接着做。
- 每局换图时直接从池子里拿一张，用过的随旧世界一起删掉。池子空了才照原来的办法现场生成。
- 落点附近几乎全是海的地图会自动扔掉。BingoReloaded 选落点时抽到海就一直重抽，这种图会把服务器卡死。
- 玩家在等待区一直有生命恢复和饱和（回饱食度），不受摔落伤害；进比赛世界就取消。

`/jmaps` 查看进度，需要 `jinkramaps.admin` 权限，默认 OP 有。

配置在 `plugins/JinkraMaps/config.yml`，改完要重启：

| 项目 | 作用 |
| --- | --- |
| `maps` | 备多少张 |
| `radius`、`nether-radius` | 每张提前生成的范围，从 0,0 往四面各多少格 |
| `idle-seconds` | 没人多少秒后开始 |
| `parallel-chunks` | 同时生成多少个区块，越大越快、越占 CPU |
| `other-servers` | 还要看哪些子服有没有人，写地址和端口 |

- BingoReloaded 的 `teleportMaxDistance` 要小于这里的 `radius`，否则玩家会落到没生成过的地方。
- 等待区默认是名为 `world` 的世界。不是的话，在 BingoReloaded 的 `config.yml` 里加一行 `slattLobbyWorld: 世界名`。

## 安装

从 [Releases](https://github.com/Jinkra/JinkraMaps/releases) 下载 `JinkraMaps.jar`，放进服务器的 `plugins` 文件夹，重启。

## 编译

需要 JDK 25 以上。把依赖放进 `libs` 文件夹：

- `libraries`：启动过一次的 Paper 1.21.4 服务端生成的依赖文件夹，整个复制过来
- `BingoReloaded-*.jar`

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1 -Jdk "JDK 所在的文件夹"
```

成品是 `dist\JinkraMaps.jar`。

© Made by [Jinkra](https://jinkra.slatt.cn)
