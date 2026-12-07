# harmony-poc：手机应用能否自己连上本机 hdcd？

“鸿蒙版 Shizuku”的可行性验证：一个普通 HarmonyOS 应用通过 `127.0.0.1:<无线调试端口>` 连上手机自己的 hdcd，完成 HDC 握手并执行 shell 命令（`uitest` 等）。

- `tools/hdc_mini.py`：Mac 端参考客户端，约 200 行 Python，直接讲 HDC 协议，不依赖 hdc 二进制。
- `tools/tcp_tap.py`：抓包代理，调协议时用。
- `app/`：ArkTS（Stage 模型）应用，逻辑与 `hdc_mini.py` 相同，跑在手机上连 `127.0.0.1`。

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

注意事项：
- 第一次用 `uitest uiInput inputText` 往数字输入框里填端口，只进去了一个字符，连接报 `2301115 Operation in progress`（也去掉了多余的 `bind`）。现在可以从启动参数传端口：
  `hdc shell aa start -b dev.miubridge.hdcpoc -a EntryAbility --ps port <端口> [--ps cmd '...'] [--ps loop <秒>]`。
- 端口每次重开无线调试都会变，应用目前要手动填。
- 无线调试 / 开发者模式关掉后 hdcd 不在，应用也就没法用（例如为了汇丰关掉开发者模式时）。

### 对“鸿蒙版 Miu Bridge”的含义

- 能力上可行：应用自己就能拿到 shell 身份，用 uitest 读界面、注入输入、截图，不需要电脑。
- 最大的障碍是**后台冻结**：普通应用进后台约 5 秒就被冻结，没法常驻接 Claude 的请求。后续要看：长时任务（`backgroundTaskManager.startBackgroundRunning`，比如数据传输/音频类型）、前台服务式的实况窗/通知，或者在 shell 侧常驻一个进程（例如用 hdc 起一个 `uitest` 守护或自己的二进制）由应用转发。
- 端口发现：可以考虑扫描本机端口（只扫 127.0.0.1，不扫局域网），或者在 shell 侧把端口写到应用可读的位置。

### 复现

```bash
# 编译（DevEco Studio 已装在 /Applications，签名在 DevEco 里自动生成，存在 app/.sign 和 ~/.ohos/config，不进 git）
cd harmony-poc/app
C=/Applications/DevEco-Studio.app/Contents
DEVECO_SDK_HOME=$C/sdk PATH=$C/tools/node/bin:$C/tools/hvigor/bin:$PATH \
  hvigorw assembleHap --mode module -p product=default -p buildMode=debug --no-daemon
hdc install -r entry/build/default/outputs/default/entry-default-signed.hap
hdc shell aa start -b dev.miubridge.hdcpoc -a EntryAbility --ps port <端口>
hdc shell "hilog -x | grep HDCPOC"
```
