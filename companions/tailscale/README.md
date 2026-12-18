# etats — Eta 的 Tailscale 子程序

内嵌 [Tailscale](https://tailscale.com)（tsnet）的 Go 子程序，供 Eta 安卓
App 以子进程方式运行。它加入用户自己的 tailnet，通过 Tailscale Funnel
开一个公网 HTTPS 入口，把请求反向代理到 Eta 本地的 MCP 入口。

构建产物是 arm64 二进制，命名为 `libetats.so` 放进
`app/src/main/jniLibs/arm64-v8a/`，这样安卓会把它解压到 nativeLibraryDir，
App 可以直接 exec（安卓不允许 exec 普通数据目录里的文件）。

## 环境变量

| 变量 | 必填 | 说明 |
| --- | --- | --- |
| `ETA_TS_DIR` | 是 | tsnet 状态目录（节点身份持久化在这里，权限会被收紧到 0700） |
| `ETA_TS_UPSTREAM` | 是 | Eta 本地 MCP 入口，`127.0.0.1:port` 形式 |
| `ETA_TS_SECRET` | 是 | 转发时加到请求头 `X-Eta-Tailscale` 的密钥，Eta 侧据此确认请求来自本子程序 |
| `ETA_TS_HOSTNAME` | 否 | 节点在 tailnet 里的主机名，默认 `eta` |

## stdin 协议（App → 子程序，每行一个 JSON）

第一行必须带网络快照——安卓 11+ 的子进程读不了网卡和 DNS 配置，
App 要用 ConnectivityManager 拿到后交过来：

```json
{"net":{"ifaces":[{"name":"wlan0","addrs":["192.168.1.10/24"]}],"default":"wlan0","dns":["192.168.1.1"]}}
```

- `ifaces[].addrs` 是 CIDR 形式；`default` 是默认路由所在网卡名；
  `dns` 是 DNS 服务器地址列表。
- 网络变化时再发一行新的 `net`，子程序会更新网卡/DNS 并 rebind
  （netmon InjectEvent + magicsock DebugRebind）。
- 登出：`{"logout":true}`，子程序调 LocalClient.Logout（15 秒超时）
  后发 `loggedOut` 事件并退出。
- stdin 关闭 → 子程序退出（不登出，节点身份保留，下次启动免登录）。

## stdout 协议（子程序 → App，每行一个 JSON 事件）

```json
{"state":"login","url":"https://login.tailscale.com/a/..."}
{"state":"funnel","url":"https://login.tailscale.com/...","user":"someone@example.com"}
{"state":"ready","url":"https://eta.<tailnet>.ts.net","user":"someone@example.com"}
{"state":"error","message":"..."}
{"state":"loggedOut"}
```

- `login`：需要用户打开 `url` 完成 tailnet 登录（WatchIPNBus 的
  BrowseToURL；同一 URL 不重复发）。
- `funnel`：Funnel（或 HTTPS）尚未在 tailnet 开通，`url` 是开通页；
  子程序每 5 秒重试 ListenFunnel，同一 URL 只发一次。用户开通后
  自动继续，不用重启子程序。
- `ready`：Funnel 监听已开、TLS 证书已预取，`url` 即公网入口。
- `error`：致命错误，子程序随后以非零码退出。
- `loggedOut`：已登出，子程序随后退出。

stderr 是人类可读日志（里程碑 + 每条代理请求的 method/path/status/耗时）。
绝不记录请求头和正文，path 不带 query string。

## 转发规则

- 请求反向代理到 `http://$ETA_TS_UPSTREAM`，流式转发
  （`FlushInterval=-1`，SSE/MCP streaming 不缓冲）。
- 调用方自带的 `X-Eta-Tailscale*`、`X-Eta-Caller*` 头一律剥掉，
  防止伪造；然后由子程序写入：
  - `X-Eta-Tailscale: $ETA_TS_SECRET`
  - `X-Eta-Caller: <真实调用方地址>`（Funnel 连接取 FunnelConn 的 Src，
    否则取 RemoteAddr 的 host）

## 安卓适配说明

- 网卡：`netmon.RegisterInterfaceGetter` 返回 App 交来的网卡
  （`AltAddrs` 为 CIDR 解析出的 IPNet，保留主机地址）。
- DNS：`net.DefaultResolver` 用 PreferGo + 自定义 Dial，轮询 App 交来的
  DNS，备用 223.5.5.5 / 1.1.1.1 / 8.8.8.8，端口 53、单次超时 3 秒。
- 默认路由：`netmon.UpdateLastKnownDefaultRouteInterface(默认网卡名)`。
- CA 证书：`SSL_CERT_DIR` 未设时设为
  `/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts`。
- 换网 rebind：注册了 localapi 自定义路径 `eta-rebind`
  （POST + PermitWrite 时 `NetMon().InjectEvent()` +
  `LocalBackend().DebugRebind()`），收到新 `net` 后用
  `LocalClient.DoLocalRequest` 调它。
- 证书 handler：Tailscale 在安卓构建里省略了证书 LocalAPI handler，
  而 Funnel 的 TLS 监听要靠它取证书。`android.go` 里在
  `//go:build android` 下自行注册 `cert/` handler（校验
  PermitWrite||PermitCert，从 `/localapi/v0/cert/<domain>` 取域名，
  `GetCertPEMWithValidity(ctx, domain, 0)`，按 `?type=key/pair/默认`
  返回 KeyPEM/CertPEM，`tsweb.HTTPStatuser` 错误透传状态码）。

非安卓平台（`other.go`）是空桩，上游证书 handler 本就存在，
所以桌面上也能构建、跑单元测试和冒烟。

## 构建

需要 Go 工具链（本机没有时下官方 tarball 到 `~/workspace/toolchain/go`）：

```sh
export PATH=$HOME/workspace/toolchain/go/bin:$PATH
export GOPATH=$HOME/workspace/toolchain/gopath
export GOCACHE=$HOME/workspace/toolchain/gocache
cd companions/tailscale
GOOS=android GOARCH=arm64 CGO_ENABLED=0 \
  go build -trimpath -ldflags="-s -w" \
  -o ../../app/src/main/jniLibs/arm64-v8a/libetats.so .
```

内存紧的机器上构建时加 `GOMEMLIMIT=512MiB GOFLAGS=-p=2` 防 OOM。

单元测试（桌面平台即可，不需要 tailnet）：

```sh
go test ./...
```

## 许可

见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)：本子程序基于
tailscale.com（BSD-3-Clause），整体思路借鉴 Mika
（Apache-2.0，github.com/wangzan101/Mika）。
