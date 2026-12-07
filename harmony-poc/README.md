# harmony-poc：手机应用能否自己连上本机 hdcd，并在后台长期执行指令？

“鸿蒙版 Shizuku”的可行性验证：一个普通 HarmonyOS 应用通过 `127.0.0.1:<无线调试端口>` 连上手机自己的 hdcd，完成 HDC 握手并执行 shell 命令（`uitest` 等）。第二轮把“后台常驻 + 双向通道”也跑通了：应用只负责拉起一个 shell 侧守护进程，守护进程用一条手机主动外连的公网 TLS 连接收发指令。

- `tools/hdc_mini.py`：Mac 端参考客户端，约 200 行 Python，直接讲 HDC 协议，不依赖 hdc 二进制。
- `tools/tcp_tap.py`：抓包代理，调协议时用。
- `tools/bridge_daemon.sh`：手机侧守护进程（uid 2000，`setsid` 脱离），一条全双工 TLS 连接收命令、回结果。
- `tools/tls_relay.js`：公网 relay 参考实现（Node，无依赖，自签名 TLS）。
- `tools/relay_client.py`：Mac 端控制器（纯标准库），发命令、收结果。
- `app/`：ArkTS（Stage 模型）应用，逻辑与 `hdc_mini.py` 相同，跑在手机上连 `127.0.0.1`；第二轮增加了“把守护脚本推下去并 `setsid` 拉起”的 bootstrap。

## HDC 协议（TCP 通道）

依据 [openharmony/developtools_hdc](https://gitee.com/openharmony/developtools_hdc) 的 `src/common/session.*`、`serial_struct*.h`、`src/daemon/daemon.cpp`，并已在真机（HOP-AL10，HarmonyOS 7.0.0.111，hdcd `Ver: 3.2.0f`）上验证。

**包格式**：`PayloadHead`（11 字节，packed）+ head + data

| 字段 | 长度 | 值 |
|---|---|---|
| flag | 2 | `"HW"`（浏览器测试里的 `PACKET_FLAG incorrect 47 45` 就是这里收到了 `"GE"`） |
| reserve | 2 | 0 |
| protocolVer | 1 | 1 |
| headSize | 2 | 大端 |
| dataSize | 4 | 大端 |

head 是 `PayloadProtect`，类 protobuf 编码（varint 字段）：`1:channelId 2:commandFlag 3:checkSum(0) 4:vCode(必须 0x09)`。

**握手**（命令 `CMD_KERNEL_HANDSHAKE=1`，channel 0，payload 是 `SessionHandShake`：`1:banner "OHOS HDC" 2:authType 3:sessionId 4:connectKey 5:buf 6:version`）

1. C→D `AUTH_NONE(0)`，buf = TLV(`authtype`=`1`)，version 必须 ≥ `"Ver: 3.0.0b"`（空串会被当成旧客户端拒绝）。TLV = 16 字节 tag + 16 字节十进制长度（都用空格右补齐）+ 值。
2. D→C `AUTH_PUBLICKEY(3)`，buf = TLV(`authtype`=`1`)，表示用 RSA-3072 + SHA512 签名。
3. C→D `AUTH_PUBLICKEY`，buf = `主机名 + "\x0c" + PEM 公钥`（RSA-3072 的 `-----BEGIN PUBLIC KEY-----` PEM，长度必须是 625 字节）。
   hdcd 在 `/data/service/el1/public/hdc/hdc_keys` 里查这把公钥；查不到就 fork 出 **`/system/bin/hdcd_user_permit`** 弹“是否允许调试”框（主机名和公钥 SHA256 通过 `persist.hdc.client.*` 参数传给它，结果从 `persist.hdc.daemon.auth_result` 读：1 = 仅本次，2 = 始终允许并写入 hdc_keys）。等待期间 hdcd 先回一个 `AUTH_OK`，TLV 里 `daemonauthstatus=DAEMON_UNAUTH`、`emgmsg=[E000002]...`。
4. D→C `AUTH_SIGNATURE(2)`，buf = 随机 token。
5. C→D `AUTH_SIGNATURE`，buf = base64(RSA-PSS-SHA512 签名(token))。
6. D→C `AUTH_OK(4)`，TLV 含 `devname`、`daemonauthstatus=SUCCESS`、`supportfeatures=heartbeat,encrypt_tcp` 等，随后 `CHANNEL_CLOSE`。

客户端不在 TLV 里声明 `encrypt_tcp` 时，hdcd 走上面的明文 RSA 签名流程，不需要 TLS-PSK。

**执行命令**：在新的 channelId 上发 `CMD_UNITY_EXECUTE(1001)`，payload 是命令行；hdcd 回 `CMD_KERNEL_ECHO_RAW(10)` 输出块，最后回该 channel 的 `CMD_KERNEL_CHANNEL_CLOSE(2)`。

## 结果

### 1. Mac 端协议验证（2026-12-07）：成功

```
$ python3 tools/hdc_mini.py 192.168.71.26:33795 -- echo ok
[  0.78] > HANDSHAKE AUTH_NONE sid=923922140
[  0.81] < HANDSHAKE PUBLICKEY banner=b'OHOS HDC' ver=b'Ver: 3.2.0f' buf=33B
[  0.81] > HANDSHAKE AUTH_PUBLICKEY (625B PEM)
[  0.83] < HANDSHAKE SIGNATURE banner=b'OHOS HDC' ver=b'Ver: 3.2.0f' buf=20B
[  0.84] > HANDSHAKE AUTH_SIGNATURE
[  0.94] < HANDSHAKE OK banner=b'OHOS HDC' ver=b'Ver: 3.2.0f' buf=203B
[  0.94]   AUTH_OK tlv={'emgmsg': '', 'devname': 'localhost', 'daemonauthstatus': 'SUCCESS', '1200': 'enable', 'supportfeatures': 'heartbeat,encrypt_tcp'}
[  0.94] > UNITY_EXECUTE ch=746042923 'echo ok'
ok
[  1.17] < CHANNEL_CLOSE (command finished)
```

（用的是 Mac 上 hdc 已授权的 `~/.harmony/hdckey`，所以没有弹框。）

### 2. 手机上的应用（2026-12-07，真机）：成功

**结论：能。** 普通第三方 HarmonyOS 应用（只申请了 `ohos.permission.INTERNET`）可以用 TCPSocket 连上 `127.0.0.1:<无线调试端口>`，完成 HDC 握手，以 `uid=2000(shell)` 执行命令，`uitest dumpLayout` 也能用。

| 要记录的事 | 结果 |
|---|---|
| 首次连接是否弹授权框 | 弹。hdcd 先回 `DAEMON_UNAUTH` + `[E000002]`，拉起 `hdcd_user_permit` 授权框；约 5 秒后用户确认，握手继续，拿到 `SUCCESS`。 |
| 授权后是否记住 | 记住（当时选的是“始终允许”）。第二次连接直接走 公钥 → 签名 → OK，不再弹框。密钥存在应用自己的 preferences 里，卸载应用会丢，届时需要重新授权。 |
| 执行命令 | 成功：`echo ok`、`id`（`uid=2000(shell) ... context=u:r:sh:s0`）、`uitest dumpLayout -p /data/local/tmp/poc.json`（58520 字节）。单条命令往返约 50–100 ms。 |
| 退后台多久被挂起/杀死 | **约 5 秒内就被冻结**：15:51:11 进后台，原定 15:51:16 的 tick 没出现。6 分钟后进程仍在（没被杀）。15:57:37 切回前台，循环立刻恢复，**同一条 hdc 连接仍然可用**（hdcd 没因心跳超时断开）。 |

截图：[evidence-first-run.png](evidence-first-run.png)（首次运行：授权等待 → AUTH OK → 命令输出）。

### 3. 后台常驻 + 双向通道（2026-12-07 第二轮）

**结论：能，但边界很清楚。** 普通应用自己不能常驻；把执行器放到 shell 侧（`uid=2000`，`setsid`）后，它可以长期在后台收指令、执行、回结果；应用只负责在前台或长时任务窗口里**拉起/重启**这个守护进程。链路用一条手机主动外连的公网 TLS 连接，不需要电脑常驻，也不需要 root。

#### 3.1 应用侧后台冻结与长时任务

- 普通应用进后台约 **5 秒被冻结**（不杀进程），回前台后同一条 hdc 连接仍可用。
- `backgroundTaskManager.startBackgroundRunning`（`DATA_TRANSFER` 连续任务）只能续约 **约 10 分钟**，之后被系统回收，不足以常驻。
- 所以“应用进程常驻”这条路走不通；**shell 守护进程才是常驻载体**。

#### 3.2 shell 守护进程能活多久

- `setsid sh -c '...'` 能脱离 hdc channel：进程 `PPID=1`，不持有 hdcd 的 fd，能扛过 channel 关闭、熄屏和锁屏。
- 上一轮的 `alive2` 探针进程（PID 63921，`PPID=1`）从 `01:44` 一直跑到本轮 `18:24`，约 **16 小时**（`/data/local/tmp/alive2` 日志在 16:11 被截断，但进程仍在写），远超“应用后台 5 秒/连续任务 10 分钟”。
- **自编译原生 ELF 无法执行**：`Permission denied`，连 `/lib/ld-musl-aarch64.so.1 ./bin` 也不行。所以守护进程只能用系统自带工具拼。
- **本轮守护进程实测**：
  - `aa force-stop dev.miubridge.hdcpoc` 之后仍能执行命令（`SURVIVES-APP-FORCESTOP`）。
  - 熄屏 20 秒后仍能执行命令（`SCREEN-OFF-OK`）。
  - relay 重新部署后守护进程自动重连（不需要应用参与）。
  - 一次 TLS 连接卡在“TCP ESTABLISHED 但 relay 收不到 `BIDI`”的黑洞时，45 秒看门狗杀掉并重试，约 49 秒后恢复。
- 守护进程的 fd 只有 `/dev/null`、协进程管道和到 relay 的 socket，**没有 hdcd 的 socket**；因此 hdcd 退出/无线调试关闭不会直接带走它。**但“关开发者模式”是否会让系统清理 shell 进程，本轮没有实测**（不改系统设置）；重启手机则一定不存活。

#### 3.3 fifo 与 SELinux：为什么放弃命名管道

- `/data/local/tmp` 下 `mkfifo` **能创建**节点（`u:object_r:data_local_tmp:s0`），但 `cat fifo`、`echo >fifo`、`exec 3<>fifo` 全部 `Permission denied`。即“建得出、open() 不了”。
- 其他候选目录：`/dev/shm` 连 `ls` 都 `Permission denied`；`/mnt`、`/storage` 不可写；`/data/local/tmp/{ecd,debugserver,kingkongDir}` 也创建不了 fifo。**唯一对 shell 可写的目录就是 `/data/local/tmp`**。
- `openssl s_server` 在手机 shell 里 **不能 `bind/listen`**：`BIO_listen ... Permission denied`。所以手机不能自建 loopback relay，必须**主动外连**公网 relay；这也排除了“在手机上起一个本地 TLS 服务端自测”的方案。
- 结论：双向通道不靠 fifo，改用 **mksh 协进程**。

#### 3.4 mksh 协进程：这台机器上的关键细节

HarmonyOS 的 `/bin/sh` 是 **mksh R59**，支持协进程：

```sh
openssl s_client -quiet -ign_eof -connect HOST:PORT |&
CPID=$!
print -p "BIDI $TOKEN"          # 写协进程 stdin
IFS= read -r -p line            # 读协进程 stdout
{ printf 'CHUNK %s %s\n' "$id" "$b64"; } >&p   # 大输出直接流进协进程
```

踩过的坑（都已在脚本里规避）：

| 坑 | 现象 | 处理 |
|---|---|---|
| `-quiet` 不隐含 `-ign_eof` | 这个 OpenSSL 3.0.9 构建里，stdin 一关 `s_client` 约 1 秒就退出，relay 看到连上又断 | 显式加 `-ign_eof` |
| `-no_ign_eof` | stdin EOF 时 `s_client` 在数据写完前退出，上行 `OUT` 丢 | 上行也用 `-ign_eof` + relay 收到 `OUT/END` 后关连接 |
| `read -t` 与协进程 | 超时会把协进程关掉，之后 `print -p` 静默失败（`sh: print: -p: no coprocess`） | 不用 `read -t`；由 relay 每 5 秒 `PING` 驱动手机回 `ALIVE` |
| 命令替换/变量保存大输出 | mksh 约 128KB 截断，100KB 以上结果变空 | `>&p` 流式输出 + `CHUNK/END` 分块（每块 30KB base64） |
| Relay 代理空闲 | Railway TCP proxy 对单方向空闲约 15 秒会断 | 双向 5 秒心跳：relay `PING` / 手机 `ALIVE` |
| 重连黑洞 | 旧连接刚断时新连接可能 TCP ESTABLISHED 但 relay 收不到 `BIDI` | 45 秒连接看门狗，杀掉重试 |

系统自带工具盘点：**有** `openssl`（3.0.9，`s_client`/`s_server` 都在）、`mkfifo`、`base64`、`xxd`、`timeout`、`sed`、`sqlite3`、`ftpget`/`ftpput`、`setsid`、`tee`；**没有** `nc`、`awk`、`tr`、`curl`。`s_server` 虽然存在，但 shell 不允许 listen（见 3.3）。

#### 3.5 Relay 协议与实测

一条 TLS 连接全双工（`BIDI`），不是两条单向连接。手机侧：`s_client` 用 `|&` 起协进程，`read -p` 收命令，`>&p` 回结果；relay 侧：Node `tls.createServer`，按行转发。

| 方向 | 行 | 说明 |
|---|---|---|
| 手机→relay | `BIDI <token>` | 首行，注册为 agent |
| relay→手机 | `OK` | 注册确认 |
| relay→手机 | `PING` | 每 5 秒，兼作保活 |
| 手机→relay | `ALIVE <epoch>` | 收到 PING / 空闲时回 |
| relay→手机 | `CMD <id> <base64-cmd>` | 一条 shell 命令 |
| 手机→relay | `CHUNK <id> <base64>` | 结果分块，每块 30KB base64 |
| 手机→relay | `END <id>` | 结果结束 |
| relay→controller | `CHUNK/END`、`EVENT agent-online/offline` | 控制器重组 |

- relay 在 agent 离线时把 `CMD` 排队（最多 120 秒/50 条），agent 上线后 flush。
- relay 收到**任意字节**就更新 `lastSeen`；75 秒没有任何数据才判 agent 死（避免大 `CHUNK` 传输中途被误杀）。
- 手机侧 45 秒看门狗：`BIDI` 后 45 秒没收到 `OK` 就杀掉 `s_client` 重试。
- 参考实现：`tools/tls_relay.js`、`tools/relay_client.py`、`tools/bridge_daemon.sh`。

**延迟/吞吐实测**（手机在中国，临时 relay 在 Railway US，经 TCP proxy）：

| 项目 | 结果 |
|---|---|
| `echo` 命令 relay 端 `CMD`→`END` | 0.79 秒 |
| `sleep 3` 命令 | 3.80 秒（链路开销约 0.8 秒） |
| 控制器单条命令总耗时（含新建控制 TLS） | 约 2 秒 |
| 首次连接 / 重连 | 8–45 秒（代理黑洞时看门狗 45 秒重试；正常 8–23 秒） |
| 100KB 输入的 base64 结果（133KB） | 46.6 秒 |
| 243,147 字节 layout JSON 的 base64（324,196 字节） | 117.5 秒，**SHA256 与手机一致**（`0e73302a...`） |

即：**文本命令可用（约 1 秒/条），大结果能完整传但很慢（~2.8KB/s）**。同一台手机直接向 httpbin 发 324KB POST 只要 11 秒（~29KB/s），所以瓶颈在 Railway TCP proxy/链路，不在手机或协议；生产应把 relay 放到香港/新加坡等近端，或换更合适的 TCP 通道。

#### 3.6 应用 bootstrap：应用怎么拉起守护进程

`Index.ets` 增加了 `--ps daemon 1 --ps relay <host:port> --ps token <token>` 启动参数：

1. 应用照常连 loopback hdcd、完成握手；
2. 从 rawfile 读 `bridge_daemon.sh`，base64 后通过 `CMD_UNITY_EXECUTE` 执行：
   `printf %s '<b64>' | base64 -d > /data/local/tmp/mb/bridge_daemon.sh && chmod 755 ... && (setsid sh ... &) ; sleep 1; cat daemon.pid`
3. 守护脚本自己写 `daemon.pid`；如果已有存活实例就直接退出，避免重复连接；
4. hdc channel 在约 1.3 秒内正常 `CHANNEL_CLOSE`，应用不需要等守护进程。

实测：

- 应用 18:20:17 完成 bootstrap，`ps` 看到 `PPID=1` 的守护进程；`aa force-stop` 应用后，守护仍在，relay 命令仍返回。
- 熄屏 20 秒后命令仍返回。
- relay 重新部署后守护自动重连；应用不需要在前台。
- 应用被冻结后**不能**看护守护进程；只有在应用前台或 ~10 分钟连续任务窗口内，才能再次拉起。守护进程自身只有一个重连循环，没有额外 supervisor。

同步 rawfile：改完 `tools/bridge_daemon.sh` 后运行 `tools/sync-rawfile.sh`，再编 HAP。

#### 3.7 仍然存在的限制

- **重启手机**：shell 进程全部消失，应用默认不会自启；需要用户打开应用，或系统允许自启/后台拉起。
- **关开发者模式 / 关无线调试**：已启动的守护没有 hdcd fd，结构上应存活；但本轮没有实测（不改系统设置）。关闭后应用无法再拉起新守护；如果系统在关开发者模式时清理 shell 进程，守护也会没。
- **系统内存回收/省电策略**：没有 root，无法保证 shell 进程永不被杀；守护被系统杀掉后，只能等应用下次前台/长时任务窗口再拉起。
- **Relay 是外部依赖**：公网 relay 的延迟和吞吐决定体验；本轮 Railway US 链路大结果只有 ~2.8KB/s。生产建议近端 relay + 端到端加密。
- **安全**：token 就是执行权限；relay 能看到明文命令/结果。生产至少要做 TLS 证书校验、token 轮换、命令白名单/审计，最好端到端加密。
- **大结果**：`CHUNK` 能完整传，但慢；截图/大 JSON 建议压缩后再传，或改走更快的通道。

### 对“鸿蒙版 Miu Bridge”的含义

- 能力上可行：应用自己就能拿到 shell 身份，用 uitest 读界面、注入输入、截图，不需要电脑；后台执行器则可以放到 shell 守护进程里，应用只做 bootstrap。
- 真正的常驻瓶颈不是“应用能不能连 hdcd”，而是**系统对普通应用的后台冻结**和**对 shell 进程的回收策略**。前者用“shell 守护 + 应用拉起”绕开，后者没有 root 无法彻底解决。
- 最现实的形态：用户打开一次应用（或应用在前台/连续任务窗口）→ 应用拉起守护 → 守护保持一条到近端 relay 的 TLS 连接 → agent 通过 relay 发命令。重启手机或守护被杀后，需要用户再打开一次应用。
- 这次验证的是“能长期收指令并执行”的**最小闭环**，不是生产级常驻；要产品化，还需要解决自启、守护 supervisor、近端 relay、加密和权限审计。

### 复现

```bash
# 编译（DevEco Studio 已装在 /Applications，签名在 DevEco 里自动生成，存在 app/.sign 和 ~/.ohos/config，不进 git）
cd harmony-poc
tools/sync-rawfile.sh
cd app
C=/Applications/DevEco-Studio.app/Contents
DEVECO_SDK_HOME=$C/sdk PATH=$C/tools/node/bin:$C/tools/hvigor/bin:$PATH \
  hvigorw assembleHap --mode module -p product=default -p buildMode=debug --no-daemon
hdc install -r entry/build/default/outputs/default/entry-default-signed.hap

# 普通命令模式
hdc shell aa start -b dev.miubridge.hdcpoc -a EntryAbility --ps port <端口>

# 守护进程模式（先准备好公网 relay，见下）
hdc shell aa start -b dev.miubridge.hdcpoc -a EntryAbility \
  --ps port <端口> --ps daemon 1 \
  --ps relay <relay-host>:<relay-port> --ps token <token>

hdc shell "hilog -x | grep HDCPOC"
```

Relay（自签名证书 + 公网 TCP 端口；示例）：

```bash
cd harmony-poc/tools
openssl req -x509 -newkey rsa:2048 -keyout key.pem -out cert.pem -days 30 -nodes -subj /CN=miu-relay
PORT=9443 RELAY_TOKEN=$(openssl rand -hex 16) node tls_relay.js
# 用 Railway / VPS 把这个 9443 暴露成公网 TCP；然后：
python3 relay_client.py --host <host> --port <port> --token <token> --cmd 'id; echo relay-ok'
```

Railway 示例（需要账号）：

```bash
# 在只含 tls_relay.js、cert.pem、key.pem、package.json 的目录
railway init --name miu-harmony-relay
railway add -s relay -v PORT=9443 -v RELAY_TOKEN=<token>
railway up -d -y
railway tcp-proxy create --port 9443 -s relay
```

### 文件

| 文件 | 作用 |
|---|---|
| `tools/hdc_mini.py` | Mac 端 HDC 参考客户端 |
| `tools/tcp_tap.py` | 调试抓包代理 |
| `tools/bridge_daemon.sh` | 手机侧守护进程（mksh 协进程 + 单条全双工 TLS） |
| `tools/tls_relay.js` | 公网 TLS relay（Node，无依赖） |
| `tools/relay_client.py` | Mac 端控制器 |
| `tools/sync-rawfile.sh` | 把守护脚本同步进 app rawfile |
| `tools/lock_screen_probe.sh` | 熄屏/锁屏/虚拟屏只读探针（第三轮） |
| `app/entry/src/main/resources/rawfile/bridge_daemon.sh` | 应用 bootstrap 用的守护脚本副本 |

## 熄屏 / 锁屏 / 虚拟副屏实测（第三轮，2026-12-07）

设备：HOP-AL10，HarmonyOS 7.0.0.111，hdcd 3.2.0f，`uitest 7.0.0.1`。
所有命令都以 `uid=2000(shell)` 身份执行；临时文件统一放 `/data/local/tmp/mb2/`。
下文 `H=~/.local/bin/hdc`，`T=<ip:port>`（端口每次重开无线调试会变）。

### 结论速览

| 问题 | 结论 |
|---|---|
| A1 `dumpLayout`（熄屏/锁屏） | **不能看到真实前台应用**：只返回 `com.ohos.sceneboard` 锁屏壳；`-b <app>` 返回 420B 空布局。PIN 界面能拿到 Bouncer 节点。 |
| A2 截图（熄屏/锁屏） | **不能信**：熄屏时 `uitest screenCap` 返回最后一帧缓存（多次抓取 MD5 相同、时钟冻结），不是黑屏；PIN 界面截图主区域是黑屏（只有状态栏）。 |
| A3 注入输入（熄屏/锁屏） | **熄屏时不能落到应用**：`uiInput` 全部返回 `No Error`，但解锁后计算器仍为空。PIN 状态没有替用户输密码，未做穿透验证。 |
| A4 唤醒 / 过 keyguard | **能唤醒，不能过 PIN**：`power-shell wakeup` / `keyEvent Power` 能亮屏；swipe/Home 到 PIN bouncer 即止；锁屏下 `aa start` 明确报 10106102。 |
| B1 从 shell 建虚拟屏 | **不能**。虚拟屏是系统应用 API；本机 `ACCESS_VIRTUAL_SCREEN` 只有 2 个华为系统应用持有。 |
| B2 `uitest` 指定 displayId | **工具支持，但没有副屏**：`dumpLayout -d`、`screenCap -d`、`uiInput ... [displayId]` 都存在；本机只有 display 0。 |
| B3 `aa start` 到副屏 | **不能**：`aa` 没有 display 参数；应用内 `StartOptions.displayId` 才可指定屏幕。 |

**总评：A = 部分能（只有亮屏前台能真正操作；熄屏/锁屏不能）；B = 不能（uitest 有 displayId 参数，但零售机 shell / 普通应用建不出副屏）。**

**测试边界（重要）**：这台手机设了数字锁屏密码（PIN bouncer 证据见下），所以 **(b) 仅熄屏无密码** 这个状态在本机无法构造；下面所有“熄屏”数据都是“熄屏 + 有 PIN 的 keyguard”下取的。19:17 观察到另一个会话把 ehi（`cn.ehi.carservice`）拉到前台并操作手机，故 19:15 之后的截图不作为证据；本文引用证据截止 19:14。

### (a) 亮屏前台基线：uitest 正常

打开计算器（`aa start -a CalculatorAbility -b com.huawei.hmos.calculator`），抓布局后在 (170,1441)/(1093,1258)/(478,1441)/(1093,1543) 依次点击 `1 + 2 =`：

```bash
$H -t $T shell "uitest uiInput click 170 1441; uitest uiInput click 1093 1258; \
  uitest uiInput click 478 1441; uitest uiInput click 1093 1543; \
  sleep 1; uitest dumpLayout -p /data/local/tmp/mb2/layout_calc_in.json"
```

布局里出现：

```
TextInput '3' [44,291][1220,484]
```

说明亮屏前台时 `dumpLayout` 读到的是真实应用树，`uiInput` 也真的落到了应用上。

### (b) 仅熄屏无密码：本机测不了

本机有 PIN，无法在不改系统设置的前提下构造“无密码 keyguard”。需要一台没设密码的手机，或用户临时关掉锁屏密码后自测；命令见文末“需要你在 PIN 锁屏下自测的命令”里的 (b) 部分。

### (c) 熄屏 / PIN 锁屏：逐项结果

#### A1. `dumpLayout` 看到的是锁屏壳，不是应用

熄屏后抓布局：

```bash
$H -t $T shell "power-shell suspend; sleep 2; \
  uitest dumpLayout -p /data/local/tmp/mb2/layout_off2.json"
$H -t $T file recv /data/local/tmp/mb2/layout_off2.json ./layout_off2.json
```

解析出的窗口只有：

```
WindowScene  com.ohos.sceneboard [0,107][1264,1848]
WindowScene  com.ohos.sceneboard [0,0][1264,159]
```

加 `-b` 指定计算器也拿不到应用：

```bash
$H -t $T shell "uitest dumpLayout -b com.huawei.hmos.calculator \
  -p /data/local/tmp/mb2/lock_bcalc.json"
# 文件只有 420 字节：
# {"attributes":{...,"bounds":"[0,0][0,0]",...},"children":[]}
```

在 PIN 输入界面，`dumpLayout` 能拿到锁屏自己的节点（不是应用）：

```
id: BouncerView
id: BouncerView_Screen_Lock_Home
id: Digital_PSD_Input_Tip
id: screenLock_Text_enterPsd
id: numKeyBoard
text: 未识别成功，点击此处重试
```

所以：**锁屏时 `dumpLayout` 返回的是 keyguard/锁屏系统 UI，不是锁屏后面的应用；`-b` 也看不到背后应用。**

#### A2. 截图：熄屏时是“陈旧缓存帧”，不是黑屏

```bash
$H -t $T shell "power-shell suspend; sleep 2; \
  uitest screenCap -p /data/local/tmp/mb2/screen_off1.png; sleep 60; \
  uitest screenCap -p /data/local/tmp/mb2/screen_off2.png; date"
```

三次抓取（含 1 分钟后）MD5 完全相同：

```
76325a6917d7eb5d267fce23a811e4de  screen_off1.png
76325a6917d7eb5d267fce23a811e4de  screen_off2.png
76325a6917d7eb5d267fce23a811e4de  screen_off3.png
```

系统 `date` 已经是 `19:09:19`，但图里的锁屏时钟还停在 `07:08` —— 说明 `screenCap` 截图返回的是**屏幕熄灭前最后一帧缓存**，不是实时画面，也不是黑屏。agent 只看截图会以为屏幕没变。

PIN bouncer 期间截图主区域是黑的（`64160` 字节，只有状态栏），但同一时刻 `dumpLayout` 仍能列出 `BouncerView`/数字键盘节点。**截图黑 + 布局有节点** 是 PIN 安全界面的典型组合；本机没有单独区分“安全窗口保护导致的黑屏”与“屏幕已熄”，但两者对 agent 的结论相同：截图不可信。

另外两个细节：

- `uitest screenCap` 不管 `-p` 后缀写 `.png` 还是 `.jpeg`，实际内容都是 PNG；`file` 会报 PNG。
- `/system/bin/snapshot_display` 要求后缀必须是 `.jpeg`，否则报 `suffix must be .jpeg`；它只支持 `-i 0`（本机），熄屏状态下的独立对比未取得干净样本（测试中途被另一个会话占用），命令见文末。

#### A3. 注入输入：返回 `No Error`，但熄屏时没有落到应用

熄屏前计算器是空的。`power-shell suspend` 后依次注入 `5 + 3 =`：

```bash
$H -t $T shell "for xy in '478 1238' '1093 1258' '865 1441' '1093 1543'; do \
  uitest uiInput click \$xy; done"
```

每条都输出 `No Error`、`rc=0`。随后 `power-shell wakeup`、上滑、`keyEvent Home` 解锁，计算器仍然是空的（没有 `8`），历史记录里也只有之前的 `1+2=3`。结论：**熄屏时 `uiInput` 的点击被丢弃/被 keyguard 吃掉，没有落到锁屏后的应用。**

更危险的是：`uiInput` 即使参数非法也返回 0：

```
$H -t $T shell "uitest uiInput click 100 100 1"
Invalid display id.
# rc=0
```

所以 bridge **不能把 `uitest` 的退出码当成功**，必须用 `dumpLayout`/截图 diff 验证效果。

PIN 状态下没有做输入穿透测试：在 PIN 键盘上点按等于替用户试密码，可能触发失败计数/锁定；按任务约束没有做。

#### A4. shell 能唤醒，但不能过 PIN

```bash
$H -t $T shell "power-shell suspend"   # SuspendDevice is called
$H -t $T shell "power-shell wakeup"    # WakeupDevice is called
$H -t $T shell "uitest uiInput keyEvent Power"   # No Error
```

- 三种都能让屏幕亮/灭；`keyEvent Power` 最可靠。
- `power-shell wakeup` 有时返回 `WakeupDevice is called` 但屏幕仍是黑的（只有状态栏），再用 `keyEvent Power` 才能点亮；实现里应把 Power 当兜底。
- 亮屏后可以注入上滑手势，但只会走到 PIN bouncer；`keyEvent Home` 也过不了 PIN。
- 注：19:10–19:11 有两次 `Home`/上滑后回到了计算器，但当时 keyguard 已经处于解锁/信任态；随后 PIN bouncer 出现后，同样的 `Home`/swipe 只能停在 bouncer。不能把那次当成“shell 能过 PIN”。
- 锁屏下启动应用直接失败：

```
error: failed to start ability.
Error Code:10106102  Error Message:The device screen is locked during the application launch, unlock screen failed.
Error cause: The current mode is developer mode, and the screen cannot be unlocked automatically
```

`aa` 二进制里也有同样的两条字符串：`The current mode is developer mode, and the screen cannot be unlocked automatically` / `Failed to unlock the screen in developer mode`。**开发者模式下 shell 不能自动解锁屏幕；有 PIN 时也没有可用的“划开 keyguard”路径。**

### B. 虚拟副屏 / 隐藏屏

#### B1. shell 不能创建虚拟屏

本机只有 display 0：

```bash
$H -t $T shell "snapshot_display -i 1 -f /data/local/tmp/mb2/vd1.jpeg"
```

```
error: displayId 1 invalid!
tips: supported displayIds:
	0
```

对应地：

```bash
uitest dumpLayout -d 1 ...   # DumpLayout failed:Get window nodes failed
uitest screenCap -d 1 ...    # ScreenCap failed: Failed to get display pixelMap
uitest uiInput click 100 100 1   # Invalid display id.
```

系统里也没有可用的建屏 CLI：`/system/bin` 里跟屏幕相关的只有 `snapshot_display` 和 `render_service`（后者是渲染服务，不是建屏工具）；`uinput` 这个版本没有 `-D`（不能指定显示器）；`hidumper -s 4607 -a '-a'`（DisplayManagerService）对 shell 只返回服务头，没有内容。

真正能建虚拟屏的是系统应用 API：

- `display.createVirtualScreen`（API 16+）需要 `ohos.permission.ACCESS_VIRTUAL_SCREEN`，该权限是 `system_basic`、系统授权、受限开放（官方明确场景是连车机/眼镜）。
- `screen.createVirtualScreen` 需要 `ohos.permission.CAPTURE_SCREEN`，且**仅系统应用可用**。

本机权限实际持有者（`atm dump -t -p ...`）：

```
$H -t $T shell "atm dump -t -p ohos.permission.ACCESS_VIRTUAL_SCREEN"
Permission: ohos.permission.ACCESS_VIRTUAL_SCREEN
Total Tokens: 2
537719853: com.huawei.hmos.visionglass
537747476: com.huawei.hmos.huaweicast

$H -t $T shell "atm dump -t -p ohos.permission.CAPTURE_SCREEN"
Permission: ohos.permission.CAPTURE_SCREEN
Total Tokens: 12
536888343: com.ohos.sceneboard
537098217: com.huawei.hmos.inputmethod
537301697: com.huawei.hmos.screenreader
537586558: com.huawei.hmos.screenshot
537684972: com.huawei.hmos.screenrecorder
...（均为系统应用）
```

`ACCESS_VIRTUAL_SCREEN` 只有华为眼镜/投屏两个系统应用；`CAPTURE_SCREEN` 的 12 个也全是系统应用（桌面、输入法、截屏、录屏、无障碍等）。**普通应用（包括自签名 HAP）不在其中，声明权限也拿不到。**

结论：**shell 身份不能创建虚拟屏；普通应用也不能。** 只有华为系统签名 + ACL 的系统应用（visionglass / huaweicast 这类）才可能；或者 root/自编译系统镜像直接调 `IDisplayManager::CreateVirtualScreen`。

#### B2. uitest 的 displayId 支持

`uitest` 的帮助里明确有：

```
screenCap   -d <displayId>      specifies the screen
dumpLayout  -d <displayId>      specifies the locate screen of the target window
uiInput click/doubleClick/longClick <x> <y> [displayId]
uiInput swipe/drag <from_x> <from_y> <to_x> <to_y> [velocity] [displayId]
uiInput keyEvent <keyID/Back/Home/Power> [displayId]
uiInput inputText <x> <y> <text> [displayId]
```

实测 `-d 0` 正常；`-d 1` 被 DisplayManager 校验拒绝。也就是说：**工具链本身支持指定屏；缺的是屏幕，不是参数。** 如果系统应用建出了副屏，`uitest` 理论上可以用 `-d <id>` 读写/注入那块屏；本机没有副屏，无法进一步验证虚拟屏上的行为。

#### B3. `aa start` 能不能把应用拉到副屏

不能。`aa start` 的 usage 里只有：

```
[-d <device-id>] ... [--wl <window-left>] [--wt <window-top>] [--wh <window-height>] [--ww <window-width>]
```

`-d` 是分布式 device-id，`--w*` 是主屏上的窗口几何，**没有 displayId**。

应用内可以通过 `StartOptions.displayId`（API 14+，-1 当前屏、0 主屏、正整数指定屏）把 UIAbility 启动到指定屏；但这要在应用代码里调用 `startAbility`，shell 的 `aa` 不暴露这个参数。而且锁屏时 `aa start` 本身就会报 10106102，连主屏应用都拉不起来。

要“把应用放到副屏并用 uitest 驱动”，至少需要三件事同时成立：

1. 有人先创建一块虚拟屏（系统应用权限，见 B1）；
2. 应用用 `StartOptions.displayId` 把 Ability 启到那块屏（应用内代码，shell 不行）；
3. `uitest -d <id>` 能读到那块屏（工具支持，但本机无屏可验）。

**这三步在普通 shell / 自签名应用身份下都过不了第 1 步，所以整体结论是“不能”。**

### 对 Miu Bridge 的含义

- **鸿蒙零售机上没有 Android 式的 `--new-display` 后台虚拟屏**。上一轮 Android 版 `helper` 用 shell 创建后台 display 的架构不能直接搬到 HarmonyOS：`ACCESS_VIRTUAL_SCREEN` 是系统级受限权限，普通 HAP 拿不到。
- agent 只能操作**物理主屏**。这意味着工作期间屏幕必须亮着且已解锁；熄屏/锁屏后 `dumpLayout` 只看到锁屏壳、截图是陈旧帧、注入静默失效。
- 不要用 `screenCap` 判断“手机现在是什么画面”：熄屏时会返回最后一帧缓存。至少同时看 `dumpLayout` 的 `bundleName`（锁屏时是 `com.ohos.sceneboard`）和截图 MD5/时间。
- 不要用 `uitest` 的 `rc` 判断成功：非法 displayId、锁屏注入都可能 `rc=0`。要用操作前后的布局/截图 diff 验证。
- 需要“用户看不见”的自动化，在零售鸿蒙上目前只有两条路：华为系统签名应用（拿 `ACCESS_VIRTUAL_SCREEN`），或定制系统/root。普通应用最现实的做法是**在用户知情、屏幕亮着且解锁时工作**，用 `power-shell timeout -o <ms>` 临时延长熄屏时间（结束 `-r` 恢复），但这会占用物理屏，不是隐藏屏。

参考文档：

- [@ohos.display — display.createVirtualScreen（API 16+，ACCESS_VIRTUAL_SCREEN）](https://developer.huawei.com/consumer/en/doc/doccenter-references/api/js-apis-display#displaycreatevirtualscreen16)
- [screen.createVirtualScreen（系统接口，CAPTURE_SCREEN）](https://atomgit.com/openharmony/docs/blob/fe08a93f6acd207c04e74c0250d0e7d0de4dbf2b/en/application-dev/reference/apis-arkui/js-apis-screen-sys.md)
- [虚拟屏幕使用（华为开发者问答：system_basic、受限开放、车机场景）](https://developer.huawei.com.cn/consumer/cn/forum/topic/0203231498985221891?fid=0109140870620153026)
- [@ohos.app.ability.StartOptions（displayId）](https://developer.huawei.com/consumer/cn/doc/doccenter-capabilities/api/js-apis-app-ability-startoptions)

### 需要你在 PIN 锁屏下自测的命令

先设置变量（端口以当前 `hdc list targets` 为准）：

```bash
HDC=~/.local/bin/hdc
T=192.168.71.26:33795          # 端口变了就改这里
D=/data/local/tmp/mb2
OUT=./lock-probe-pin           # 本机保存目录（已在 .gitignore）
mkdir -p "$OUT"
```

#### 1) 只读：锁屏布局 + 截图 + snapshot（不输入任何密码）

手机亮屏、停在 PIN 输入界面时执行：

```bash
$HDC -t $T shell "mkdir -p $D; cd $D; date; \
  uitest dumpLayout -p pin_layout.json; echo dump_rc=\$?; \
  uitest screenCap -p pin_screen.png; echo cap_rc=\$?; \
  snapshot_display -i 0 -f $D/pin_snapshot.jpeg; echo snap_rc=\$?; \
  md5sum pin_layout.json pin_screen.png pin_snapshot.jpeg 2>/dev/null; \
  ls -l pin_layout.json pin_screen.png pin_snapshot.jpeg 2>/dev/null"

$HDC -t $T file recv $D/pin_layout.json "$OUT/pin_layout.json"
$HDC -t $T file recv $D/pin_screen.png "$OUT/pin_screen.png"
$HDC -t $T file recv $D/pin_snapshot.jpeg "$OUT/pin_snapshot.jpeg"
```

期望回报：

- `pin_layout.json` 里出现 `BouncerView` / `Digital_PSD_Input_Tip` / `screenLock_Text_enterPsd` / `numKeyBoard`；
- `pin_screen.png` 很可能是黑屏（安全窗口），`pin_snapshot.jpeg` 也请对比；
- 如果 `pin_screen.png` 不是黑屏而是锁屏时钟，请把图发回来（说明这版系统没有对 bouncer 做截图保护）。

#### 2) 唤醒 / 上滑 / Home（不会输密码）

```bash
$HDC -t $T shell "power-shell wakeup; echo wake=\$?; sleep 1; \
  uitest uiInput keyEvent Home; echo home=\$?; sleep 2; \
  uitest screenCap -p $D/pin_after_home.png"

$HDC -t $T shell "uitest uiInput swipe 632 1700 632 300 800; echo swipe=\$?; \
  sleep 2; uitest screenCap -p $D/pin_after_swipe.png"
```

期望：仍然停在 PIN bouncer（或锁屏），不会进桌面。

#### 3) 输入是否穿透到锁屏后的应用（用 Back，不碰 PIN 键盘）

先在**已解锁**状态打开计算器并清零：

```bash
$HDC -t $T shell "aa start -a CalculatorAbility -b com.huawei.hmos.calculator; \
  sleep 2; uitest uiInput click 170 833"
```

然后手动锁屏、停在 PIN 界面，执行：

```bash
$HDC -t $T shell "uitest uiInput keyEvent Back; echo back=\$?; sleep 1"
```

再手动解锁，抓一次布局：

```bash
$HDC -t $T shell "uitest dumpLayout -p $D/pin_after_back.json"
$HDC -t $T file recv $D/pin_after_back.json "$OUT/pin_after_back.json"
python3 - "$OUT/pin_after_back.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
print([c.get('attributes', {}).get('bundleName') for c in d.get('children', [])])
PY
```

期望：解锁后计算器仍是前台（Back 被 keyguard 吃掉）。如果变成了桌面/其他应用，说明 Back 穿透到了应用，请回报。

**不要**在 PIN 键盘区域做 `click`/`inputText` 来测穿透——那等于替你试密码，可能触发失败计数。这个测试刻意只用 Back。

#### 4) (b) 仅熄屏无密码（可选，需要临时关掉锁屏密码）

本机有 PIN，无法测。若你愿意临时关掉锁屏密码（测完再开），在“无密码、仅熄屏”下重复：

```bash
$HDC -t $T shell "power-shell suspend; sleep 2; \
  uitest dumpLayout -p $D/nopin_off_layout.json; \
  uitest screenCap -p $D/nopin_off_screen.png"

$HDC -t $T shell "power-shell wakeup; sleep 1; \
  uitest uiInput keyEvent Home; sleep 2; \
  uitest dumpLayout -p $D/nopin_after_home.json; \
  uitest screenCap -p $D/nopin_after_home.png"
```

期望：无密码时 wakeup + Home 能直接进桌面；如果进不去，说明这版 keyguard 连无密码状态也不让 shell 过。

### 复现脚本

```bash
cd harmony-poc
HDC_TARGET=192.168.71.26:33795 tools/lock_screen_probe.sh capture on
HDC_TARGET=192.168.71.26:33795 tools/lock_screen_probe.sh off
HDC_TARGET=192.168.71.26:33795 tools/lock_screen_probe.sh pin
HDC_TARGET=192.168.71.26:33795 tools/lock_screen_probe.sh virtual
```

`off` 会自动 `power-shell suspend` → 抓 `off` → `wakeup` → 抓 `wake` → `timeout -r`；有 PIN 时唤醒后请人工解锁。`pin` 只做只读抓取，不输入按键。
