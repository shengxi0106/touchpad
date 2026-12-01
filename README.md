# 触控板桥 · Touchpad Bridge

把一部闲置的安卓手机（或任意一台 iPhone / 电脑的浏览器）变成安卓平板的**触控板 + 小键盘**。

平板连着键盘当副屏、架在支架上看资料、或者干脆没配蓝牙鼠标的时候，伸手去戳屏幕既累又慢。
这个项目让手机接管这件事：手指在手机上滑动，平板上的光标跟着走，点按、滚动、缩放、调音量亮度、
往输入框里打字全部照做。一根网线都不用插，同一个 Wi-Fi 就能用。

- 两个端都是**同一个 APK**：装手机上就是遥控器，装平板上就是被控端，自适配。
- 局域网 UDP/TCP 直连，同一 WiFi 自动发现；iPhone 不用装任何东西，Safari 打开一个地址即可。
- 零第三方依赖（连 AndroidX 都关了），纯 Android 框架 + Kotlin 标准库，APK 不到 1 MB。

![界面预览](docs/screens/preview.png)

---

## 功能

| | |
|---|---|
| **触控板** | 单指移动光标、轻点点击、双指滚动、双指捏合缩放；相对增量传输，丢包不丢位移 |
| **长按拖拽** | 手机上长按约 0.5 s 后开始拖，平板端用持续手势跟着走 |
| **小键盘** | 手机端调起输入框，文字直接写进平板当前光标所在的输入框 |
| **系统按键** | 主页、返回 |
| **音量 / 亮度** | 每按一次 ±1 档，不需要无障碍权限 |
| **光标** | 悬浮层绘制，空闲自动隐藏，不被输入法挡住（走 `TYPE_ACCESSIBILITY_OVERLAY` 层级） |
| **连接** | 同一 WiFi 下自动发现，点一下就连；也可手动填 IP |
| **网页版** | iPhone / 电脑浏览器打开 `http://<平板IP>:8890`，零安装 |

## 两种用法

| 场景 | 被控端（平板） | 遥控端 |
|---|---|---|
| 同一 Wi-Fi，安卓手机 | 装 APK，开启无障碍 + 悬浮窗 | 装同一个 APK，选「手机」角色 |
| 同一 Wi-Fi，iPhone / 电脑 | 同上 | Safari/Chrome 打开 `http://平板IP:8890` |

只走局域网。跨网络不在范围内 —— 那需要一台公网服务器做中转，往返从个位数毫秒涨到一两百毫秒，
触控板的手感就没有了，不如只把局域网这一条做到最好。

## 原理

```
 手机 / 浏览器                       平板
┌──────────────┐   UDP/TCP 8888   ┌──────────────────────────┐
│ TouchPadView │ ───────────────► │ PadServer                │
│  手势识别     │   D2 / BC / S0   │   ├─► RuntimeBus          │
│              │   PD / VOL / KI  │   ├─► CursorTimeline      │
│ PhoneLink    │ ◄──── PONG ───── │   └─► PadAccessibility ──►│ dispatchGesture
└──────────────┘                  │        CursorOverlay      │ Choreographer 插值
        ▲                         │        PadKeyboard        │ SET_TEXT / 粘贴
        │ WebSocket               │        PadControls        │ 音量 / 亮度
┌──────────────┐   HTTP + WS 8890 │                           │
│ Safari (iOS) │ ◄───────────────►│ PadWeb                    │
└──────────────┘                  └──────────────────────────┘
```

三条链路共用**同一套文本协议**：网页版把 `D2|epoch|seq|accX|accY|sendAt` 原样丢给
`PadServer`，和安卓手机端发的东西一模一样，平板侧完全不需要区分来源。

光标不跟原始坐标走，而是按「累计归一化位移」算增量（基准取触控区短边，横竖屏手感一致），
再用 `CursorTimeline` 在两次网络包之间插值，所以哪怕链路抖一下，光标的轨迹也是连续的。

## 构建

需要 JDK 17、Android SDK（compileSdk 34）。仓库自带 Gradle Wrapper：

```bash
git clone <this-repo>
cd touchpad
echo "sdk.dir=/path/to/Android/sdk" > local.properties   # 换成你的 SDK 路径
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

国内网络如果卡在下载 Gradle 发行包，把 `gradle/wrapper/gradle-wrapper.properties` 里的
`distributionUrl` 换成腾讯云或阿里云的镜像地址即可；`settings.gradle` 里的依赖仓库已经指向阿里云镜像。

仓库带了 GitHub Actions（`.github/workflows/build.yml`）：推到 GitHub 后每次提交都会自动构建，
在 Actions 页面能直接下到 `touchpad-debug` 这个 artifact，不用本地配环境也能拿到 APK。

发布版请自己生成 keystore 并在 `app/build.gradle` 里配置 signingConfig。
**keystore 和 `local.properties` 已经在 `.gitignore` 里，别提交。**

## 使用

1. 平板端打开 App → 允许通知 → 点「开启无障碍」→ 在系统设置里打开本应用的无障碍服务 → 允许「显示在其他应用上层」。
2. 平板端界面会显示本机 IP。
3. 手机端打开同一个 App → 选「手机」模式 → 同一 Wi-Fi 下会自动发现平板，点一下即连；也可以手动输入 IP。
4. 平板端显示「已连接」，手机端顶栏出现延迟数字，开始用。

## 权限说明

只申请必要的几项，逐条说明用途 —— 一个同时要「无障碍 + 悬浮窗」的侧载应用，值得被问清楚。

| 权限 | 用途 |
|---|---|
| `INTERNET` / `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE` | 局域网直连、UDP 广播发现 |
| `CHANGE_WIFI_MULTICAST_STATE` | 部分机型接收 UDP 广播需要 |
| `SYSTEM_ALERT_WINDOW` | 绘制光标悬浮层 |
| `FOREGROUND_SERVICE(_CONNECTED_DEVICE)` | 接收指令时保活，避免锁屏后被系统回收 |
| `POST_NOTIFICATIONS` | 前台服务通知（Android 13+） |
| `WAKE_LOCK` | 保持连接期间不休眠 |
| **无障碍服务** | 注入点击/滑动/手势、读取当前焦点输入框以写入文字、调音量亮度 |

无障碍服务只做三件事：注入手势、往**当前聚焦的输入框**写文字、读取窗口结构用于定位输入框。
**不联网上传任何内容**——所有数据只在你自己的局域网里传输，不经过任何服务器。

## 已知限制

- **微信 8.0.52+ 起会向无障碍服务返回「合法但为空」的节点树**（有包名、无类名、无子节点），
  因此在这个 App 里打字会提示「这个 App 屏蔽了无障碍读取」，属于对端主动防御，不是本项目能绕过的。
  项目**没有**采用伪装系统无障碍类名之类的绕法——那是外挂特征，风险不对等。
- 网页版走 WebSocket，比原生 UDP 更容易受网络抖动影响；iOS 把 Safari 挂到后台会断开连接，回到前台自动重连。
- 网页版暂不支持长按拖拽（需要系统级手势注入，浏览器里做不到）。
- 无法超过系统通知中心 / 状态栏的层级，光标在这些区域之上不可见。
- 写入文字会占用系统剪贴板（粘贴通道）。
- 长按拖拽的响应下限 = 长按时长 + 约 520 ms；光标出现比手指晚约 38 ms。

## 协议速查

行文本，`|` 分隔，首段是命令字。

| 方向 | 命令 | 说明 |
|---|---|---|
| 手机→平板 | `DR\|epoch` | 新世代：按下时重置累计量与时间轴 |
| 手机→平板 | `D2\|epoch\|seq\|accX\|accY\|sendAt` | 单指累计归一化位移 |
| 手机→平板 | `BC` / `BL` | 点击 / 长按开始 |
| 手机→平板 | `BH` / `BD\|dx\|dy\|ms` / `BE` | 长按拖拽开始 / 移动 / 结束 |
| 手机→平板 | `S0` / `SD\|dx\|dy\|ms` / `SE` | 双指滚动开始 / 移动 / 结束 |
| 手机→平板 | `P0` / `PD\|a\|b` / `PE` | 捏合开始 / 缩放系数 / 结束 |
| 手机→平板 | `M\|x\|y` | 绝对坐标（网页版一般不用） |
| 手机→平板 | `HOME` / `BACK` / `VOL\|±1` / `BRI\|±1` | 系统按键、音量、亮度 |
| 手机→平板 | `KI\|<b64>` / `KD\|<n>` / `KC` / `KE` / `KT\|<b64>\|<caret>` | 小键盘：插入 / 删除 / 清空 / 回车 / 全量文本 |
| 双向 | `PING` / `PONG\|acc` | 心跳，捎带无障碍服务是否存活；网页版用 `PING\|<ts>` 量往返时延 |

## 目录

```
touchpad/
├── app/src/main/
│   ├── java/com/shengxi/touchpad/
│   │   ├── PhoneActivity / TouchPadView / PhoneLink / PhoneClient   # 遥控端
│   │   ├── TabletActivity / PadServer / Discovery                   # 被控端
│   │   ├── PadAccessibilityService / CursorOverlayService / CursorTimeline
│   │   └── PadKeyboard / PadControls / PadWeb                       # 键盘 / 音量亮度 / 网页版
│   ├── assets/touchpad.html      # 网页版触控板（单文件，无外部资源）
│   └── res/                      # 深色界面布局与图标
└── docs/screens/                 # 截图
```

## 免责声明

本项目用于**操作自己的设备**。请只在你自己拥有或获授权的设备上使用；
不要用它绕过任何平台的风控、自动化规则或服务条款。无障碍服务权限本身具备读屏与模拟点击的能力，
请只安装你信任的、由本仓库源码构建的版本。

## 许可证

[MIT](LICENSE)
