<div align="center">

<img src="android/app/src/main/res/drawable-nodpi/icon_foreground.png" alt="VanillaPay Logo" width="128" />

# VanillaPay

[![Go](https://img.shields.io/badge/Go-1.27.3-00ADD8.svg)](https://go.dev/)
[![React](https://img.shields.io/badge/React-19-61DAFB.svg)](https://react.dev/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-336791.svg)](https://www.postgresql.org/)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg)](https://developer.android.com/)
[![Docker](https://img.shields.io/badge/Docker-Compose-2496ED.svg)](compose.yaml)

**自托管收款系统 · 使用自己的收款码，自动匹配订单并回调网站**

[部署指南](#部署指南) · [配置监控设备](#配置监控设备) · [网站接入](#网站接入) · [本地开发](#本地开发)

</div>

## 项目概述

VanillaPay 将支付宝、微信支付收款码接入支持易支付协议的网站。商户在后台上传收款码，买家在收银台扫码付款。收款手机上的 **VanillaPay Monitor** 读取到账通知并上报，服务端按渠道和实付金额匹配待支付订单，随后通知商户网站。

> [!IMPORTANT]
> 到账识别依赖 Android 系统通知。手机离线、通知内容被隐藏或后台运行受限都可能导致漏单。遇到异常，请先核对收款账户的实际流水，再手动补单。
>
> 退款需要商户在原收款渠道自行办理。后台的退款操作只记录处理结果，不会自动划转资金。

## 核心功能

- **扫码收款** · 分渠道管理收款码，设置订单有效期和金额浮动范围，区分同一时间的同金额订单。
- **设备监控** · 查看手机心跳、在线状态和到账记录，设备离线时可接收站内通知和邮件提醒。
- **网站接入** · 支持易支付 V1、V2 下单与查单，异步回调失败后自动重试，也可在订单详情中手动重发。
- **订单对账** · 按日期、渠道和状态筛选订单，查看收款趋势，导出 CSV。
- **平台管理** · 管理商户审核、订阅套餐、收款限额和公告，查看操作审计日志。
- **访问控制** · 支持两步验证、接口 IP 白名单和回调域名白名单。

## 技术栈

| 组件 | 技术 |
| --- | --- |
| 服务端 | Go 1.27.3、Chi、pgx、sqlc |
| Web 前端 | React 19、TypeScript、TanStack Router、Vite、Tailwind CSS |
| 数据库与后台任务 | PostgreSQL 17、Goose、River |
| Android 监控端 | Kotlin、Jetpack Compose、Room、WorkManager |

## 部署指南

### 1. 准备环境

以下步骤使用 [Compose 模板](compose.yaml) 在 **Linux amd64** 上部署。服务器需要安装 Docker 和 Compose 插件，准备好 HTTPS 域名、宿主机反向代理和 PostgreSQL 17。模板只启动应用，数据库需提前创建，并允许应用账号在目标库中执行迁移。

将模板单独保存到部署目录，避免把含凭据的配置提交到仓库。在该目录中执行以下命令，创建应用可写的数据目录并生成加密密钥。

```bash
sudo install -d -m 0750 -o 65532 -g 65532 /data/docker/vanillapay/data
openssl rand -base64 32
```

### 2. 修改配置

编辑部署目录中的 `compose.yaml`，替换以下配置。请限制配置文件的读取权限，并将加密密钥与数据备份分开保管。

| 配置项 | 填写内容 |
| --- | --- |
| `services.app.image` | 将占位镜像替换为 `lorikein12138/vanillapay:latest`，也可用 `ghcr.io/lorikein12138/vanillapay:latest` |
| `PUBLIC_BASE_URL` | 站点公开地址，如 `https://pay.example.com`，末尾不加斜杠 |
| `DATABASE_URL` | 宿主机 PostgreSQL 连接串，按实际情况填写账号、密码和库名，凭据中的特殊字符需做 URL 编码 |
| `APP_ENCRYPTION_KEY` | 上一步生成的 Base64 密钥，升级或恢复时沿用原值 |

模板采用宿主机网络，应用只监听 `127.0.0.1:18080`，默认只信任来自 `127.0.0.1/32` 的代理。使用同机 Nginx 时，可将以下内容加入已配置 HTTPS 的 `server` 块。

```nginx
location / {
    proxy_pass http://127.0.0.1:18080;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    client_max_body_size 8m;
}
```

### 3. 启动并初始化

```bash
docker compose up -d --wait app
docker compose ps
docker compose logs app | grep 'Administrator initialization code' | tail -n 1
```

启动时会先执行数据库迁移。待容器状态为 `healthy` 后，访问站点的 `/console/setup`，使用日志中最新的初始化码创建管理员。初始化完成前重启服务会更换初始化码，请勿公开启动日志。

进入管理控制台，在「系统设置」中配置邮件并发送测试邮件。在「套餐」中新建套餐，然后在「商户」中创建商户并为其开通套餐。商户也可通过 `/register` 注册，按站点设置完成审核。

### 4. 升级与备份

升级前记录当前镜像摘要，备份 PostgreSQL 数据库和 `/data/docker/vanillapay/data`。确认目标版本后，在部署目录执行以下命令。

```bash
docker compose pull app
docker compose up -d --force-recreate --wait app
curl -fsS http://127.0.0.1:18080/health/ready
```

待就绪检查返回 HTTP 200 后，再检查站点和设备状态。数据库迁移只向前执行，跨迁移回滚时还需恢复与旧版本匹配的数据库备份。

## 配置监控设备

准备一台能接收到账通知的 **Android 8.0 及以上** 手机。每个商户同时绑定一台手机。

1. **上传收款码**。商户登录后，在「收款码」中上传支付宝或微信支付的收款码，确认对应渠道已启用。
2. **安装监控端**。在「监控设备」中下载 VanillaPay Monitor，核对 SHA-256 后安装到收款手机。正式镜像内含签名 APK，App 与服务端分别管理版本号。
3. **绑定手机**。点击「绑定设备」，在 5 分钟内用 App 扫码，或手动输入本站 HTTPS 地址和 12 位绑定码。
4. **开启监听**。授予 App 读取通知的权限，打开收款应用的到账提醒。按手机系统提示设置自启动、后台运行和电池优化，点击「开始监听」，回到商户后台确认设备在线。
5. **验证到账**。「测试支付」会发生真实收款，但不会回调商户网站。在「接入配置」中创建一笔小额测试订单，按收银台显示的金额付款，再核对收款流水、设备记录和订单状态。验证回调时，请从接入的网站发起订单。

## 网站接入

从商户后台「接入配置」获取接口地址和商户 PID。按网站支持的协议配置签名，商户密钥和私钥仅保存在商户服务端。

| 用途 | 易支付 V1 | 易支付 V2 |
| --- | --- | --- |
| 常规签名 | 商户 Key、MD5 | 商户私钥签名、平台公钥验签，使用 RSA-SHA256 |
| 跳转收银台 | `/submit.php` | `/api/pay/submit` |
| 创建订单 | `/mapi.php` | `/api/pay/create` |
| 查询订单 | `/api.php?act=order` | `/api/pay/query` |
| 申请退款 | `/api.php?act=refund` | `/api/pay/refund` |

下单时通过 `notify_url` 指定异步通知地址。网站收到 GET 通知后，应先验签，核对商户 PID、订单号、订单原金额和支付状态，再按订单号幂等处理。成功后返回 HTTP 200 和纯文本 `success`。请勿仅凭浏览器跳转结果发货。

完整参数、签名规则与响应格式见 [OpenAPI 契约](api/openapi.yaml)。开启金额浮动后，买家应按收银台显示的实付金额付款，异步通知中的 `money` 仍为订单原金额。

## 本地开发

准备 [Go 1.27.3](go.mod)、[Node.js 24](web/package.json) 和独立的 PostgreSQL 17 开发库。将下方的 `DATABASE_URL` 改为本机开发库的连接串，在仓库根目录使用 Bash 执行以下命令，先构建前端，再启动嵌入静态资源的 Go 服务。

```bash
npm --prefix web ci
npm --prefix web run build

export APP_ENV=development
export LISTEN_ADDR=localhost:8080
export PUBLIC_BASE_URL=http://localhost:8080
export DATABASE_URL='postgres://vanillapay@localhost:5432/vanillapay_dev?sslmode=disable'
export DATA_DIR=.local/dev-data
export TRUSTED_PROXY_CIDRS=''
mkdir -p "$DATA_DIR"
if [ ! -f .local/dev.key ]; then
  (umask 077 && openssl rand -base64 32 > .local/dev.key)
fi
export APP_ENCRYPTION_KEY="$(cat .local/dev.key)"

go run ./cmd/server migrate up
go run ./cmd/server serve
```

启动后访问 `http://localhost:8080/console/setup`，使用终端输出的初始化码创建管理员。前端开发时可另开终端运行 `npm --prefix web run dev`。普通源码构建默认不含监控端 APK。

修改接口契约后运行 `npm --prefix web run api:generate`，新增或重命名页面路由后运行 `npm --prefix web run routes:generate`。运行后端测试前，将 `TEST_DATABASE_URL` 指向独立的临时测试库。

```bash
go test -count=1 -shuffle=on ./...
npm --prefix web run lint
npm --prefix web run typecheck
npm --prefix web test
```

## 项目结构

| 目录 | 内容 |
| --- | --- |
| [cmd/server](cmd/server/) | 服务启动与数据库迁移入口 |
| [internal](internal/) | 订单、回调、设备、订阅、认证及后台任务 |
| [api](api/) | OpenAPI 接口契约 |
| [web](web/) | 收银台、商户后台与管理控制台 |
| [android](android/) | VanillaPay Monitor 源码 |
| [tests](tests/) | 接口契约、前端与端到端测试 |

完整检查与镜像发布流程见 [CI](.github/workflows/ci.yml) 和 [Release](.github/workflows/release.yml)。
