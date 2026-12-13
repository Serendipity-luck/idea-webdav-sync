# IDEA 个人设置 WebDAV 同步

面向 IntelliJ IDEA 2026.3（build 263 系列）的个人设置同步插件。设置入口为 Settings / Preferences → Tools → Personal Settings WebDAV Sync。要使用 0.3.0 的「从云端同步并应用」，请从当前源码构建并安装 `build/distributions/idea-webdav-sync.zip`。仓库中的 `dist/idea-webdav-sync.zip` 是此前发布的 0.2.0 安装包。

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

文件模板支持 `.ft`、`.java`、`.kt`、`.kts`、`.groovy`、`.scala`、`.xml`、`.html`、`.htm`、`.css`、`.js`、`.ts`、`.jsx`、`.tsx`、`.json`、`.yaml`、`.yml`、`.properties`、`.txt`、`.md`、`.py`、`.sh`、`.sql`、`.php`、`.rb`、`.c`、`.h`、`.cpp`、`.cs`、`.go`、`.rs`、`.vue`、`.svg`。扩展名区分大小写，支持 `Class.java.ft` 等复合文件名。文件模板校验 UTF-8，拒绝二进制控制字符。其他设置文件禁用 DTD 和外部实体后校验 XML。快捷键和配色类别还各自记录当前所用的方案名称。设置包排除 `options/`、项目 `.idea` 和源码。

语言下拉提供「简体中文 / English」，立即切换页面标签、类别名称、按钮、提示和操作反馈，并立即保存选择。切换不会重建表单，不会清掉尚未保存的连接输入或勾选状态。连接输入仍由 IDE 设置页的 Apply / OK 保存。核心错误统一英文，页面提供当前语言的友好摘要；不会把操作系统的中文异常直接显示在英文反馈里。

## 从云端同步并应用

1. 填写 WebDAV 地址、账号和密码，勾选要应用的类别，点击「从云端同步并应用」。插件保存当前 IDE 设置、读取一份云端设置包，然后逐文件比较所选类别。
2. 第一次同步时，云端独有的文件可导入，本机独有的文件会保留。同一路径有不同内容时，选择「保留本机」或「使用云端」。在冲突列表里选中一行，点击「查看差异」查看两边的内容。
3. 后续同步会自动应用云端单方面的新增、修改和删除，并保留本机单方面的修改。两边改成相同内容时无需选择。同一路径被两边改成不同内容时，需要逐项选择。本机保留后，相同的云端内容无需再次确认。取消会放弃本次同步。
4. 有变更时，选择「立即重启」或「稍后重启」。选择稍后可通过再次点击同步取消计划。插件在 IDE 正常退出、完成保存后重新检查待写入文件，再备份并应用。待覆盖的本机设置在此期间发生变化时，本次应用会停止，可重新同步。
5. 重新打开 IDE 后，可在设置页查看结果。应用前备份位于 IDE 配置目录下的 `.webdav-sync/backup-*.zip`。同步基线按 WebDAV 地址、账号、IDE 配置目录和所选类别保存。

同步应用只读取云端，和独立下载一样无需强 ETag。含活动方案信息的包可切换到本机可用的目标快捷键和配色方案，应用只更新相应的活动方案字段。旧包继续使用本机活动方案。如果云端变更会让当前自定义方案不可用，插件会让用户选择，默认保留。插件清单在同步页仅供查看。同步由用户点击触发。

## 上传、独立下载和备份

1. 填写 WebDAV 地址、账号、密码，至少勾选一个同步类别。预览和本机备份读取磁盘上已保存的配置，请先在 IDE 内保存需要同步的设置。
2. 点击「预览上传变更」，查看上传将在云端新增、修改、删除的数量与路径。所选类别在本机为空且云端有文件时，预览会提示上传将清空云端对应类别。勾选「插件清单」可查看云端现有清单，也可看到 `plugins.txt` 是否将新增或修改。
3. 检查预览后，点击「上传本机设置」提交预览时采集并校验的 ZIP，成功后用该 ZIP 中的所选内容更新本机同步基线。预览后本机发生变化时，请重新预览以纳入变化。ZIP 保留云端未勾选类别。连接或勾选项改变，以及每次上传尝试，都会使预览失效。
4. 首次创建使用 `If-None-Match: *`，更新使用强 ETag 的 `If-Match`。已有云端备份缺少强 ETag 时，上传预览会失败。若遇到 HTTP 412，重新预览以获取最新云端版本。上传超时时，也可重新预览确认云端状态。
5. 点击「下载恢复包」，选择 IDE 配置目录外的新文件名。插件直接读取一份最新云端备份，完整校验后把已勾选类别保存为 ZIP。此操作无需预览，也无需强 ETag。保存成功会显示 ZIP 和 IDE 配置目录的位置。
6. 「备份本机设置」将已勾选类别导出为本机 ZIP。勾选插件清单后，恢复包和本机备份才会包含 `plugins.txt`。0.3.0 支持读取旧 `IDEA-WEBDAV-1` 快照，含活动方案的包使用 `IDEA-WEBDAV-2`。使用同一 WebDAV 目录的各台 IDE 如需读取含活动方案的新包，请升级到 0.3.0。

密码通过 PasswordSafe 保存，URL、用户名、语言和类别选择保存在禁用漫游的应用设置中。连接要求 HTTPS；仅本机 localhost / 127.0.0.1 / ::1 允许 HTTP 测试，不跟随重定向。远端目录应预先创建，远端文件名固定为 `idea-settings-snapshot.zip`。

模板、检查规则和词典等仍可能含令牌、内部路径或个人信息，上传前请检查内容。ZIP 未加密，远端访问权限需自行设置。SHA-256 只验证完整性，不验证来源。单文件 2 MiB、解压总量 20 MiB、最多 1000 条目、压缩包 22 MiB；拒绝越界路径和符号链接。

## 手动离线恢复

使用「下载恢复包」保存 ZIP 后，按页面显示的 IDE 配置目录进行手动恢复。

1. 完全退出所有使用目标配置目录的 IDE 进程。
2. 在外部文件管理器备份整个目标配置目录。插件导出的有限备份不能替代完整目录备份。
3. 在配置目录外解压 ZIP，检查各文件内容和差异。
4. 手工复制 ZIP 中对应目录的设置。若需精确替换某个已选类别，先只删除该类别内受支持的文件，再复制；保留其他类别和不支持的文件，不跟随符号链接。仅覆盖同名文件会保留多余本地文件。
5. 复制设置目录即可，保留 ZIP 根目录中的清单和方案名称文件供参考。如需切换活动方案，可在 IDE 重启后通过设置页选择。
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
  -d .task-tmp/classes src/main/java/local/idea/webdav/sync/*.java src/test/java/local/idea/webdav/sync/*.java
java --add-modules jdk.httpserver -jar .task-tmp/junit.jar execute \
  --class-path .task-tmp/classes --scan-class-path --disable-ansi-colors
rm -rf .task-tmp
```

测试只操作临时目录和本机 HTTP server。测试覆盖上传预览和强 ETag、独立下载、首次冲突和重复同步、文件新增修改删除、账户和类别基线隔离、退出前本机变化、旧包和活动方案，以及中断记录的处理。符号链接和 POSIX 文件权限用例可以在 Linux 或 WSL 中运行。

## 安装与验证边界

在 IDEA Settings → Plugins → 齿轮 → Install Plugin from Disk 选择从源码构建的 `build/distributions/idea-webdav-sync.zip`，再按提示重启。若要安装此前发布的 0.2.0，则选择 `dist/idea-webdav-sync.zip`。

设置页可从 Tools 进入。由于 EAP 启动器兼容问题，构建时跳过设置搜索索引生成。此前发布的 0.2.0 安装包验证记录见 `VERIFICATION.md`。
