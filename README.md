# IDEA 个人设置 WebDAV 同步

面向 IntelliJ IDEA 2026.3（build 263 系列）的手动同步插件。设置入口为 Settings / Preferences → Tools → Personal Settings WebDAV Sync。仓库中的 `dist/idea-webdav-sync.zip` 是此前发布的 0.2.0 安装包。要使用下文介绍的上传预览和独立下载，请从当前源码构建并安装 `build/distributions/idea-webdav-sync.zip`。

## 选择同步内容和语言

设置页的每个类别都可以单独勾选，选择会立即保存。默认勾选全部九项：

| 类别 | 配置目录 / 文件 | 支持格式 |
| --- | --- | --- |
| 快捷键 | `keymaps/` | XML |
| 配色 | `colors/` | XML、ICLS（均校验 XML） |
| 代码风格 | `codestyles/` | XML |
| 实时模板 | `templates/` | XML |
| 代码检查 | `inspection/` | XML |
| 插件清单 | ZIP 中的 `plugins.txt` | 第三方插件 ID、名称、版本和启用状态，仅供查看 |
| 文件模板 | `fileTemplates/`，含子目录 | 常见文本扩展名，严格 UTF-8 校验 |
| 拼写词典 | `dictionaries/` | XML |
| 快捷操作列表 | `quicklists/` | XML |

文件模板支持 `.ft`、`.java`、`.kt`、`.kts`、`.groovy`、`.scala`、`.xml`、`.html`、`.htm`、`.css`、`.js`、`.ts`、`.jsx`、`.tsx`、`.json`、`.yaml`、`.yml`、`.properties`、`.txt`、`.md`、`.py`、`.sh`、`.sql`、`.php`、`.rb`、`.c`、`.h`、`.cpp`、`.cs`、`.go`、`.rs`、`.vue`、`.svg`。扩展名区分大小写；如 `Class.java.ft` 也受支持。文件模板只校验 UTF-8 文本并拒绝二进制控制字符，不把 Velocity 模板作为 XML 解析。其他设置文件禁用 DTD 和外部实体后校验 XML。路径检查和类别过滤共用 Java `SyncCategory` 枚举。排除 `options/`、项目 `.idea` 和源码。

语言下拉提供「简体中文 / English」，立即切换页面标签、类别名称、按钮、提示和操作反馈，并立即保存选择。切换不会重建表单，不会清掉尚未保存的连接输入或勾选状态。连接输入仍由 IDE 设置页的 Apply / OK 保存。核心错误统一英文，页面提供当前语言的友好摘要；不会把操作系统的中文异常直接显示在英文反馈里。

## 同步和备份

1. 填写 WebDAV 地址、账号、密码，至少勾选一个同步类别。预览和本机备份读取磁盘上已保存的配置，请先在 IDE 内保存需要同步的设置。
2. 点击「预览上传变更」，查看上传将在云端新增、修改、删除的数量与路径。所选类别在本机为空且云端有文件时，预览会提示上传将清空云端对应类别。勾选「插件清单」可查看云端现有清单，也可看到 `plugins.txt` 是否将新增或修改。
3. 检查预览后，点击「上传本机设置」提交预览时采集并校验的 ZIP。预览之后本机文件或插件状态发生变化时，请重新预览以纳入这些变化。ZIP 保留云端未勾选类别。连接或勾选项改变，以及每次上传尝试，都会使预览失效。
4. 首次创建使用 `If-None-Match: *`，更新使用强 ETag 的 `If-Match`。已有云端备份缺少强 ETag 时，上传预览会失败。若遇到 HTTP 412，重新预览以获取最新云端版本。上传超时时，也可重新预览确认云端状态。
5. 点击「下载恢复包」，选择 IDE 配置目录外的新文件名。插件直接读取一份最新云端备份，完整校验后把已勾选类别保存为 ZIP。此操作无需预览，也无需强 ETag。保存成功会显示 ZIP 和 IDE 配置目录的位置。
6. 「备份本机设置」将已勾选类别导出为本机 ZIP。恢复包和本机备份只有勾选插件清单时才包含 `plugins.txt`。仍支持读取旧 `IDEA-WEBDAV-1` 快照。

密码通过 PasswordSafe 保存，URL、用户名、语言和类别选择保存在禁用漫游的应用设置中。连接要求 HTTPS；仅本机 localhost / 127.0.0.1 / ::1 允许 HTTP 测试，不跟随重定向。远端目录应预先创建，远端文件名固定为 `idea-settings-snapshot.zip`。

模板、检查规则和词典等仍可能含令牌、内部路径或个人信息，上传前请检查内容。ZIP 未加密，远端访问权限需自行设置。SHA-256 只验证完整性，不验证来源。单文件 2 MiB、解压总量 20 MiB、最多 1000 条目、压缩包 22 MiB；拒绝越界路径和符号链接。

## 手动离线恢复

使用「下载恢复包」保存 ZIP 后，按页面显示的 IDE 配置目录进行手动恢复。

1. 完全退出所有使用目标配置目录的 IDE 进程。
2. 在外部文件管理器备份整个目标配置目录。插件导出的有限备份不能替代完整目录备份。
3. 在配置目录外解压 ZIP，检查各文件内容和差异。
4. 手工复制 ZIP 中对应目录的设置。若需精确替换某个已选类别，先只删除该类别内受支持的文件，再复制；保留其他类别和不支持的文件，不跟随符号链接。仅覆盖同名文件会保留多余本地文件。
5. 不把 `manifest.sha256` 或 `plugins.txt` 放入配置目录。插件清单仅作参考，不会自动安装插件。
6. 完成后启动 IDE。如需回滚，先完全退出 IDE，再从第 2 步的完整备份恢复。

## 构建与独立测试

需要 JDK 21 和本机安装的 IntelliJ IDEA 2026.3。将 IDEA 安装目录传给 Gradle wrapper。Windows PowerShell 示例适用于默认安装路径。

```powershell
.\gradlew.bat --no-daemon "-PlocalIdePath=$env:LOCALAPPDATA/Programs/IntelliJ IDEA Ultimate" buildPlugin
```

macOS 示例适用于安装在 `/Applications` 下的 IntelliJ IDEA。

```sh
./gradlew --no-daemon '-PlocalIdePath=/Applications/IntelliJ IDEA.app' buildPlugin
```

构建结果为 `build/distributions/idea-webdav-sync.zip`，可直接用于从磁盘安装。EAP 的 Gradle 测试启动器有兼容问题，可用以下独立 JUnit 命令验证核心逻辑。

```sh
mkdir -p .task-tmp/classes
curl -fL --connect-timeout 10 --max-time 45 \
  https://repo.maven.apache.org/maven2/org/junit/platform/junit-platform-console-standalone/1.12.2/junit-platform-console-standalone-1.12.2.jar \
  -o .task-tmp/junit.jar
javac --release 21 --add-modules jdk.httpserver -cp .task-tmp/junit.jar \
  -d .task-tmp/classes src/main/java/sync/*.java src/test/java/sync/*.java
java --add-modules jdk.httpserver -jar .task-tmp/junit.jar execute \
  --class-path .task-tmp/classes --scan-class-path --disable-ansi-colors
rm -rf .task-tmp
```

测试只操作临时目录和本机 HTTP server。测试覆盖上传预览的增、改、删，预览后本机变更，类别为空与读取失败，旧快照，强 ETag 和冲突拒绝，以及独立下载的校验、过滤和另存。符号链接和 POSIX 文件权限用例可以在 Linux 或 WSL 中运行。

## 安装与验证边界

在 IDEA Settings → Plugins → 齿轮 → Install Plugin from Disk 选择从源码构建的 `build/distributions/idea-webdav-sync.zip`，再按提示重启。若要安装此前发布的 0.2.0，则选择 `dist/idea-webdav-sync.zip`。

设置页可从 Tools 进入。由于 EAP 启动器兼容问题，构建时跳过设置搜索索引生成。此前发布的 0.2.0 安装包验证记录见 `VERIFICATION.md`。
