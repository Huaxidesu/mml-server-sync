# 构建与发版

## 环境

- 构建：JDK 17+（推荐 21/25），Gradle Wrapper；
- 产物：Java 8 字节码，可在 Java 8–25 运行。

## 构建

Windows：

```powershell
.\gradlew.bat build
```

Linux / macOS：

```bash
chmod +x gradlew
./gradlew build
```

产物：

```text
build/libs/mml-server-sync.jar
```

Wrapper 首次运行会把 Gradle 下到用户目录；已有 Gradle 时也可以直接 `gradle build`。
Gradle 的 `jar` 任务已经写入：

```text
Main-Class:    com.coloryr.mml.serversync.Main
Premain-Class: com.coloryr.mml.serversync.Agent
```

## 生成 index.json

发布包用 Gradle 任务生成，哈希不用手填：

```powershell
.\gradlew releaseIndex
```

默认产物：

```text
build/release/index.json
build/release/mml-server-sync-1.5.2.jar
```

- `version` / `url` 取 `build.gradle` 的版本号，jar 名固定为 `mml-server-sync-<version>.jar`；
- `sha1` / `sha256` 自动计算；
- 会自动校验 `build.gradle` 与 `Main.java` 里的 `VERSION` 一致，不一致直接报错；
- `url` 默认写相对文件名（相对 index.json 所在目录解析），要指向别处用
  `-PreleaseUrl="https://..."`；
- 备注用 `-PreleaseNotes="..."`；
- 输出目录用 `-PreleaseDir=dist`（相对路径按仓库根目录解析）。

把 `index.json` 和版本化 jar 一起传到更新索引所在目录（默认
`https://www.coloryr.com/mml-server-sync/`）即可。

## 版本号

发版时改这几处，保持一致：

- `src/main/java/com/coloryr/mml/serversync/Main.java` 的 `VERSION`；
- `build.gradle` 的 `version`；
- `CHANGELOG.md` 新增对应版本；
- 然后跑一次 `.gradlew releaseIndex` 生成 `index.json` 与版本化 jar。

## 发布端的分片与一次更新

这两个能力的主体在发布端的导出器（`GTNH290update/导出器`），客户端只负责读取产物：

- `chunk-config.json`（仓库根，纳入版本控制）：`enabled` 打开后才切片；`chunkSizeBytes` 不得超过 8 MiB，
  `minimumSizeBytes` 以下的文件不切；`wholeFileSources` 列出不切片的发布源（默认 `git.dafeimao.net`）。
- 产物：`server.json.chunks.json` 与 `chunks/<整件 SHA-256>/<片大小>/000001.part`。
  关闭 `enabled` 或没有超过门限的文件时不写索引，导出器会删掉残留索引。
- 一次更新写在旁文件 `server.json.sync.json` 的 `UpdateOnce` 段（导出器配置项 `updateOnce`），
  这些路径会从主清单 `Files` 移出并并入 `Ignore`。
- 发布顺序：先让客户端升到能读索引的版本（1.12.0），再上传片并等镜像同步，
  最后发布同一提交里的 `server.json`、`.sha1` 与 `.chunks.json`。
- 回退：关闭对应端的 `enabled`，以更高 `PackVersion` 生成普通清单并发布空索引。

### 镜像只保分片的发布形态

镜像仓库有单文件上限时（Gitee 免费版 50 MB），大文件原件放不上去。这种镜像不必复制
`files/` 里的大文件，**只放 `<清单>.chunks.json` 与 `chunks/` 即可**：

```bash
# 在发布仓库根执行，把两端的分片布局同步到镜像工作副本
rsync -av --delete desktop/server.json.chunks.json desktop/chunks/ \
      /path/to/mirror-repo/desktop/
rsync -av --delete mobile/server.json.chunks.json mobile/chunks/ \
      /path/to/mirror-repo/mobile/
```

客户端按「索引优先」取件：只要索引里有分片描述，除整件源之外的候选一律直接按片取，
不会先发一次注定 403 的整件请求。镜像上缺 `files/` 里的原件不影响同步。

镜像上 `chunks/` 只需保留**当前索引引用**的目录。片目录名就是整件的 SHA-256，
新版本模组只会产生新目录，旧目录不再被引用即可删除；导出器每次收尾会列出
「新增分片目录」与「可删除的过期分片目录」，按提示清理后重新推送，避免仓库体积只增不减。
## 自更新

启动时检查索引（默认 `https://www.coloryr.com/mml-server-sync/index.json`，与 jar 放在
同一个目录）。版本比当前程序新时，把新 jar 下到「当前 jar 同目录 / update /」下：
名为 `mml-server-sync-<版本>.jar`，旁边写 `.sha1` / `.sha256` 旁车文件；
**下一次启动**由独立类加载器加载它，本次运行仍是原版本，不会覆盖正在用的 jar。

索引格式：

```json
{
  "version": "1.5.2",
  "url": "mml-server-sync-1.5.2.jar",
  "sha1": "可选的 SHA1，填了就校验",
  "sha256": "可选的 SHA256，填了就校验",
  "notes": "可选，只写进日志"
}
```

- `url` 可以写相对地址（相对索引自身的地址解析）：index.json 与 jar 放同一个目录，
  整包传到哪个路径都能用。
- 版本只比数字段：`1.5.2 > 1.5.1 > 1.5.0`；`-beta` 这类后缀不参与比较。
- 加载前会校验：jar 结构 / CRC、启动清单与入口类、class 版本、以及下载时记下的哈希；
  不通过就跳过并删掉坏包，回退到当前版本。
- 换索引：`--update-index <URL>`、`-Dmml.serverSync.updateIndex=...`、
  `MML_SERVER_SYNC_INDEX=...`；本地调试可用 `file:///D:/.../index.json`。
- **多源回落**：索引可以写多个地址，按顺序尝试，前一个取不到（连不上、返回网页、
  不是 JSON、缺 `version` / `url`）才用下一个。命令行与系统属性 / 环境变量用逗号分隔，
  jar 同目录 `mml-server-sync-index.txt` 一行一个。某个源明确答复「已是最新」时立即停止，
  不再问后面的源。全部取不到时只逐条记日志，不影响同步。

  推荐把国内镜像写在第一行、主索引库写在第二行：

  ```text
  https://gitee.com/huaxixinaya/mml_server_instance/raw/main/index.json
  https://git.dafeimao.net/huaxidesu/mml-server-sync/raw/branch/main/index.json
  ```

  两个库的内容相同，任一个更新后把同一份 `index.json` 与更新包 jar 推到两边即可。
  没有配置文件时才回落到 GitHub Release，因此**默认源始终是最后的选择**，不会被镜像覆盖。
- 关掉自更新：`--no-update`、`-Dmml.serverSync.update=false`、`MML_SERVER_SYNC_NO_UPDATE=1`。
- 索引必须是 JSON：地址被指到网页（常见于域名首页）时只记一行
  `更新索引返回的是网页而不是 JSON，跳过自更新`，不影响同步。
- 任何一步失败只记一行日志，不影响同步本身。

清单源与自更新索引没有关系：索引管的是**程序**升级，清单源管的是**资源**，
两者都支持写多个地址并按顺序切换，只是查找位置与文件名不同。清单源的写法见
[sync.md](sync.md#清单源与切换)。