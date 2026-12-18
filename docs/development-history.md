# UniFlash · 历史研发记录（v0.4.8 及以前）

这些记录用于复现之前的实验，旧操作入口已改版。以[当前使用说明](../README.md)为准。

## v0.4.8 · 只读确认 USB 读取范围，暂不重试安装

V0.5.0 原包 usbplug 实测：LBA 1、64、8192、18432 非全 CC，247810、目标首块及旁边扇区、30535679 均为全 CC。末扇区的读数不能证明备份 GPT 缺失。M10 BSP 引用的 [U-Boot 读取实现](https://github.com/UNIHIKER/u-boot/blob/5b81de8d89b8a29a65e24f2d25ac10792713ab47/cmd/rockusb.c) 在请求结束超出 [65536 扇区](https://github.com/UNIHIKER/u-boot/blob/5b81de8d89b8a29a65e24f2d25ac10792713ab47/include/rockusb.h) 时返回整段 CC。RAM usbplug 是否相同需单独验证。

读取芯片后点击「只读检查 32 MiB 边界与 GPT」。若 LBA 65535 单读及复读一致且非全 CC，而跨界读取 65535–65536 全 CC，则同一扇区的返回内容随请求范围改变，不能当作实际介质内容。保留写入前拦截。可在已正常运行且从板载 eMMC 启动的 M10 Linux 终端独立核对：`dd if=/dev/mmcblk0 bs=512 skip=1398784 count=32 | sha256sum`。确认实际读取 16384 B，V0.5.0 参考值为 `d9c608cb628d1a9d7909e161e34fdc674882459dd0ec7903e4b6cd1d7f5e7db0`。

## v0.4.7 · 对比两个 RAM Loader，暂不重试安装

旧 Loader 三次回读的 CRC32 都是 `564D56C2`，与 16 KiB 全 `CC` 的模拟结果及差异统计相符，尚不能确定 eMMC 的实际内容。新版逐字节统计 CC 并增加 GPT、旧 rootfs 超级块、目标前后等单扇区对照；安装前如发现首块全 CC 会拒绝开始。先使用旧 ARM64 ZIP 做只读诊断，再断电按 Home 重连，选择「从 V0.5.0 原始 7Z 提取 RAM Loader」和「加载到 RAM」，重新授权、读取芯片、重复只读诊断。第二种方式提取的是包内 BOOT 的 471/472 条目（DDR 18432 B、usbplug 167936 B），只在内存中运行。若新设备无法识别，记录描述符即可。

## v0.4.6 · 首块回读差异排查

v0.4.5 真机首次写入 LBA 1398784–1398815 后回读不一致，未继续写入其余分区、GPT 或 IDB。此区间仍属于旧系统 rootfs。写入和读取的状态包通过不代表数据已正确落盘。原因待查，暂不重复安装。

在 Loader 下读取芯片信息后，点击「只读诊断首块 · 选择 V0.5.0 原包」。校验原始 7Z 的 SHA-256，从 IMG 偏移 174838196 实际提取 16384 字节，核对独立参考摘要（CRC32 `E650E6CB`）。用 16 KiB、4 × 4 KiB、延时 500 ms 再读 16 KiB 三种方式比对同一范围，不执行写入。日志包含校验值、差异统计和首个差异位置，不打印板上旧数据。此操作不需要 9 GB 暂存空间。

## UniFlash v0.4.5 · 实机覆盖测试（暂停）

**仅用于可清空的测试板。会覆盖原系统和文件；中断后可能需要重新刷机。** 限定官方 V0.5.0 原始 7Z、RK3308、30535680 扇区、已实测的旧五分区或本工具生成的八分区主表，以及传统 IDB 标识。未验证其他硬件。手机需 9 GB 空余空间，解压暂存文件关闭后释放。

1. 移除 TF 卡和外设。使用稳定的 OTG 供电，按 Home 上电。授权，导入 ARM64 工具 ZIP 并加载到 RAM。设备重新出现后重新授权，点「读取芯片信息」。
2. 在设备卡片选择「选择 V0.5.0 原始 7Z 并安装」。选择之前通过校验的系统 7Z，而非 Loader ZIP。确认后自动预检、解压并安装，不用另做一次固件分析。分析区开关不影响安装流程。
3. 手机暂存完整 IMG。原包 SHA-256、解压条目 CRC、IMG MD5、六段 CRC 和 IDB 检查通过后，再次核对已打开的设备。首个写入为目标 rootfs 开头 16 KiB，此时已经修改旧系统。随后按最多 128 KiB 一块，检查命令应答并逐块读回对比。遇到错误立即停止，保留报错阶段和地址，不自动重试。
4. 写入顺序为 rootfs、boot、recovery、misc、清理 swap 和 overlayfs 两端各 4 MiB 旧签名、trust、uboot、备份 GPT、主 GPT、IDB。不是安全擦除。参考官方 [initramfs](https://github.com/UNIHIKER/unihikerM10-product-BSP/blob/main/initramfs/mk/initramfs/init) 和 [flash-sdcard.sh](https://github.com/UNIHIKER/unihikerM10-product-BSP/blob/main/device/rockchip/common/scripts/flash-sdcard.sh) 的首次初始化机制。此顺序是 UniFlash 的实现，不代表与闭源 `upgrade_tool uf` 完全相同。
5. 再次核验主备 GPT 和 IDB 后请求重启。保持供电，观察首次安装到语言界面或稳定 Logo。传输完成、设备接受重启和新系统启动是不同的验证点。失败时复制日志，若主表或 IDB 已损坏导致预检拒绝，使用官方 Batch Tool 进行恢复。

开发测试：`UNIFLASH_INSTALL_TEST=/绝对路径/官方.7z ./gradlew :app:testDebugUnitTest --rerun-tasks` 使用临时普通文件模拟设备，需要约 17 GB 可用空间，不访问 USB。模拟测试不能验证硬件写入和冷启动。

## 阶段 4.3 · UniFlash v0.4.4

**真机只读与内存演练通过**（Pixel 7a，Android 17）：完整模拟耗时 156.2 秒，477 块、镜像 MD5、7Z 和六段 CRC32 通过，组装的 IDB 哈希与下方参考值一致。板上实读 LBA 64 头为 DDR 36 扇区、引导载荷 276 扇区；因规格与目标不同，未读取剩余 IDB。主 GPT 有效，LBA 30535679 未见备份 GPT 签名。目标主备 CRC 和八分区回读来自内存，不是设备写入结果。

进入 4.4 前需核对升级时旧数据的处理：原 rootfs 范围覆盖新 swap、overlayfs 及新 rootfs 未被载荷填满的尾部。不能把未携带镜像的区域当成空白。需确认首启初始化策略，以及实际写入、回读和断电重启表现。

1. 选择官方 V0.5.0 原包，快速模式即可。核对 RKFW 外层和 RKAF 内层 MiniLoader 一致，解析 `FlashData` / `FlashBoot`，在内存中生成 340 扇区的 IDB（LBA 64–403）。对整个 174080 B 的结果计算 SHA-256，必须与独立编译的 Rockchip `MakeIDBlockData` 参考输出 `6a60be06432710f4b0569dd0d5778b4f63b19ba031c43b7f14a54d1077ba58c1` 一致。此 IDB 不等于 RAM 引导用的 usbplug，也不是直接复制 MiniLoaderAll.bin。
2. 按阶段 2 进入 Loader、读取芯片信息，点「只读检查引导区 · 演练 GPT」。先读取板上 GPT 和 LBA 64，IDB 头规格一致才继续读取并对比整个 IDB。旧版样本的引导载荷为 276 扇区，V0.5.0 为 336 扇区，差异本身不表示损坏。
3. 在内存中按实测扇区数生成目标保护 MBR、主备 GPT，保留 `rootfs` PARTUUID `2a975457-7408-4fda-bd37-22b8d2df5b6f`，其余 GUID 按官方工具策略随机生成。对 30535680 扇区，主区 0–33，overlayfs 18176000–30535646，备份 GPT 30535647–30535679。使用同一只读解析器回读内存副本。桌面稀疏文件已通过 `sgdisk -v`；按官方 grow 规则，最后一分区结束位置不是 2048 扇区对齐。此结果不验证实际 eMMC 启动。

参考：[rkdeveloptool main.cpp](https://github.com/rockchip-linux/rkdeveloptool/blob/master/main.cpp) 的 `create_gpt_buffer`、`prepare_gpt_backup`、`MakeIDBlockData` 及 [crc.cpp](https://github.com/rockchip-linux/rkdeveloptool/blob/master/crc.cpp)，[M10 BSP 分区参数](https://github.com/UNIHIKER/unihikerM10-product-BSP/blob/main/device/rockchip/.chips/rk3308bs-unihiker/parameter-8G.txt) 和 [Loader 构建脚本](https://github.com/UNIHIKER/unihikerM10-product-BSP/blob/main/device/rockchip/common/scripts/mk-loader-product.sh)。尚未验证闭源 `upgrade_tool uf` 的全部行为。

## 阶段 4.2 · V0.5.0 离线模拟

UniFlash v0.4.2 起，应用在前台执行解压、校验、模拟、导入 Loader、RAM 引导和 USB 读取时保持亮屏。完成、取消或失败后恢复原有设置。手动锁屏或切换到后台不保持亮屏。

v0.4.3 的完整模式会先核对官方 V0.5.0 原始 7Z 的 SHA-256，命中后按 LZMA2 字典重置点定位 477 个独立块。根据 CPU 和可用堆内存选择最多 4 路并行解码，按原顺序消费所有数据，验证 7Z 条目 CRC32、IMG MD5 和六段 CRC32。其他压缩包或资源不足时使用原串行路径。结果中显示解压方式和总耗时。开发机同包完整测试由约 122 秒降至 44 秒。

**阶段 4.2 真机验收通过**：Pixel 7a（Android 17），UniFlash v0.4.3，官方 V0.5.0 原包，4 路并行、477 块，完整解压、校验和离线模拟共 171.6 秒。7Z 条目 CRC32、IMG MD5 及下表六段的范围和 CRC32 均符合预期。未执行设备写入或回读验证。

无需接板。选择同一份官方 7Z。默认快速校验并预览 6 段数据，开启「完整解压与模拟」后重新选择文件，可在完整 MD5 校验的同一次读取中逐段计算 CRC32，对照独立解压得到的参考值。模拟按目标布局计算，**不是按现有板上的旧 GPT 写入**。只覆盖直接映射到分区的镜像；GPT 生成、引导区安装、swap 和 overlayfs 初始化不在本次模拟范围。

| 条目 | 解压后 IMG 起始字节 | 数据长度（B） | 目标 LBA | CRC32 |
| --- | ---: | ---: | ---: | --- |
| uboot | 725428 | 2097152 | 8192 | 3B635E4C |
| trust | 2822580 | 2097152 | 12288 | EA086AF1 |
| misc | 4919732 | 49152 | 16384 | 16D13407 |
| recovery | 4968884 | 52428800 | 18432 | 385F57BF |
| boot | 57397684 | 117440512 | 1169408 | E471F0FB |
| rootfs | 174838196 | 7827619840 | 1398784 | 8A7BBC93 |

共 8,001,732,608 B。rootfs 长度使用 RKAF 条目 `H` 扩展位，不能只取低 32 位；实际数据长度与分区容量不同。已用官方整包通过 JVM 快速及完整路径测试。

## 阶段 4.1 · 主备 GPT 与 V0.5.0 布局对比

按阶段 2 完成 RAM 引导，重新授权后读取芯片信息。点击「只读检查引导区 · 演练 GPT」，复制日志。基准来自已完整校验的官方镜像，已内置，无需再导入。应用重新查询容量，用 `READ_LBA` 读取 LBA 1 和主表指向的备份表（主表无效时尝试物理末扇区），每次最多 32 个扇区。检查头 CRC、条目 CRC、分区边界及两表一致性，按分区名对比起点和固定长度，另检查顺序。`overlayfs` 为动态扩展分区。

Pixel 7a 实测快速校验 2.5 秒。板上两次读取一致：主表头和条目 CRC 通过，旧版五分区，末扇区 30535679 无 GPT 签名。成功读到末扇区但未能验证备份表，原因未确定。V0.5.0 的 recovery 与旧 boot 均起于 LBA 18432，迁移需要重建分区布局。

## 阶段 3 · 在手机上分析固件

**V0.5.0 真机验收通过**：UniFlash v0.3.0 在 Pixel 7a（Android 17）上读取的 IMG 长度为 8,002,458,072 B，MD5 为 `19fd3bff3748a2eb92789d4eee8ea154`，与官方值一致。RKFW/RKAF 识别及 8 个目标分区的起点、大小或扩展属性均与桌面验证一致。V0.4.2 仅验证了官方样本头和 GPT 布局，完整包待测。

v0.4.0 默认快速路径：对大小为 1,504,000,775 B 的 7Z 计算整包 SHA-256，匹配已完整验证的样本 `e2ed5a44ebb6f15c20f56adfe24f0f332664f178d043c6e57d8c89258c7c026f` 后只解压前 1 MiB 解析分区，报告显示参考 MD5。可用 `UNIFLASH_V5_ARCHIVE` 指定官方 7Z 运行快速路径测试。其他文件或打开「强制完整解压校验」时使用下方完整流程。

无需接板。点击「下载 V0.5.0」或「下载 V0.4.2」，浏览器下载完成后在「选择固件」中选择本地 `.7z` 或解压后的 `.img`。7Z 必须包含唯一 IMG。保持应用在前台，等待校验完成，然后复制日志。可中途取消；切换应用或重启后需要重新选择文件。

应用通过文件选择器取得只读文件描述符，7Z 需要可随机访问的本地文件。使用限内存 LZMA2 流式解压，保留前 4 MiB 元数据，以 256 KiB 分块计算**解压后**的 MD5，使用 64 位长度。不再生成一份解压后的 IMG，因此除浏览器下载文件外不需要整镜像暂存空间。若提供程序只返回管道，请先把文件保存到手机。

| 样本 | 文件内实测结构 | 解析重点 |
| --- | --- | --- |
| [V0.4.2](https://download3.dfrobot.com.cn/unihiker/img/unihiker_v0.4.2_20260128_2257.7z) | GPT 主表在 LBA 1；uboot、trust、misc、boot、rootfs | 验证 GPT 头和分区数组 CRC32。rootfs 从 LBA 247808 开始，分区的目标大小不等于 IMG 文件大小。 |
| [V0.5.0](https://download3.dfrobot.com.cn/unihiker/img/unihiker_v0.5.0.md5.19fd3bff3748a2eb92789d4eee8ea154.7z) | 8,002,458,072 B；RKFW 内 RKAF 起点 358836，9 个条目；PARM 中含 8 个目标分区 | 读取 `HI` 长度扩展，核对 RK3308、包长、条目和分区位置；rootfs 起点 1398784，overlayfs 起点 18176000。不可按裸盘写入。 |

只识别已知布局。文件名中 MD5 与计算值不一致时拒绝；无已知官方摘要时仅展示分析结果，不视为已验证的官方包。校验和用于检测损坏，不是数字签名。

运行 `./gradlew :app:testDebugUnitTest` 验证异常输入。可选：通过 `UNIFLASH_V4`、`UNIFLASH_V5` 指定两份官方文件的绝对路径，运行 `./gradlew :app:testDebugUnitTest --rerun-tasks` 进行完整镜像集成测试。

## 阶段 2 · 已实测通过（Pixel 7a）

Pixel 7a（Android 17）实测：RAM 传输前后均为 `2207:330E`、`bcdUSB=0x0200`，接口 0 为 `FF/06/05`，Bulk IN `81`、OUT `02`，最大包长均为 512 B。仅用 [RKScan.cpp](https://github.com/rockchip-linux/rkdeveloptool/blob/master/RKScan.cpp) 的 bcdUSB 最低位规则会误判。v0.2.3 对此组合检查设备描述符偏移 14–16 的字符串索引：`00 00 00` 为 MaskROM 候选，`01 02 03` 为 Loader 候选。只有芯片查询通过后才确认通信。

v0.2.1 在推测 MaskROM 状态直接读芯片，首个包返回 `CBW OUT -1/31`。v0.2.2 已实测完成 RAM 传输和重新枚举，旧逻辑拦截了新设备的芯片查询。重复加载出现 `0x471 offset=0 OUT -1/4096`。**不要对重新枚举的 Loader 候选重复发送 RAM 引导。**

1. 下载[指定的官方 ARM64 ZIP](https://dfimg.dfrobot.com/64228321aa9508d63a42c28b/wiki/522d9307c8d8ef6dcb9a77156b260eed.zip)，保留原文件。手机不需要运行包内的 Linux 工具。
2. M10 按 Home 上电，授权并读描述符。如果日志显示 MaskROM，选择并校验 ZIP，点「加载到 RAM」。只使用固定 SHA-256 对应的两段引导代码，传输含 CRC 的 DDR 18434 B 和 usbplug 120834 B。
3. 保持接线，等至少 3 秒，重新扫描、按需授权并读描述符。传输完成不等于 Loader 已启动。若仍为 MaskROM、无设备或设备特征变化，保留完整日志。
4. 若显示 Loader，点「读取芯片信息（只读）」。应用按 [RKComm.cpp](https://github.com/rockchip-linux/rkdeveloptool/blob/master/RKComm.cpp) 发送 `READ_CHIP_INFO`，预期读回 16 B 数据及 13 B 状态，校验签名、标签、状态和剩余长度。
5. 芯片查询通过后点「读取存储信息（只读）」。Pixel 7a 实测芯片前四字节 `38 30 33 33`（RK3308），存储前四字节 `00 F0 D1 01`（小端 30,535,680 个 512 B 扇区，14.56 GiB）。
6. v0.2.5 兼容此 Loader 的两种实测 CSW：芯片查询 16 B 对应 `00 00 00 10`，存储查询 11 B 对应 `00 00 00 0B`。仅当签名、标签、状态码正常且实际长度与请求长度完全相符时接受该非零字段，保留 DATA 和 CSW 日志。不能据此推断写入命令的返回格式。

同一手机正常启动时读到 `0525:A4A2`（187 B），配置 2 为 RNDIS、配置 1 为 CDC-ECM。两个配置都提供 `81/02`，与烧录模式相同。网卡标识不是 M10 专属，枚举也不代表网络已连通。两次连接的编号均为 `#1002`，不能用它判定模式。

## 路线图与验收

| 阶段 | 交付 | 验收条件 |
| --- | --- | --- |
| 1 · USB 诊断 | Kotlin、Compose、USB Host；枚举、热插拔、授权、描述符、可复制日志 | 在手机上完成下方实测，区分正常启动与 Home 上电的枚举结果 |
| 2 · Rockchip 通信 | 对照 rkdeveloptool 源码，评估 Kotlin 传输层和 NDK/libusb 包装授权文件描述符两种方式 | 只读识别芯片、存储和启动状态，验证重新枚举与重新授权 |
| 3 · 镜像分析 | 对照官方脚本与 BSP，区分旧版镜像和 V0.5.0+ 升级整包；流式解压、校验、空间检查 | 官方样本解析结果与分区布局吻合，拒绝损坏或不兼容的镜像 |
| 4 · 直接烧录 | 先打通一个已验证的硬件与镜像组合；加载引导、分块写入、进度、错误处理、重启 | 在测试板上验证写入、首次安装、正常启动；区分设备重启和传输中断 |
| 5 · 产品化 | 固件下载与缓存、本地导入、前台任务、日志、离线升级介质、发布 APK | 跨手机验证供电、熄屏、剩余空间、异常退出；验证 Recovery 更新 |

官方电脑端对 V0.5.0 之前的镜像使用 rkdeveloptool 配套脚本，之后使用 upgrade_tool。不能假定两者的 `.img` 可以用同一方式写入。已有 V0.5.0+ Recovery 的设备还可按 A 上电，从 exFAT 介质根目录读取升级文件。参考：[官方烧录指南](https://www.unihiker.com/wiki/SystemAndConfiguration/UnihikerOS/unihiker_os_burn/) · [BSP](https://github.com/UNIHIKER/unihikerM10-product-BSP) · [rkdeveloptool](https://github.com/rockchip-linux/rkdeveloptool) · [USB Host](https://developer.android.com/develop/connectivity/usb/host)。

## 构建与安装

支持 Android 8.0+（API 26）。构建需 Android SDK Platform 37.1，使用 Android Studio 打开根目录，或设置 `ANDROID_HOME` 后运行 `./gradlew :app:assembleDebug`。APK：`app/build/outputs/apk/debug/app-debug.apk`。可将 APK 传到手机上安装。

## 阶段 1 实机记录

1. 开启手机 OTG（如有开关），打开应用，确认 Host 能力和空列表。先用 OTG 转接头和 USB 数据线正常连接 M10，复制诊断日志。
2. 拔线断电，移除 TF 卡和外设，按住 Home 接入手机，看到设备出现再松手。记录 VID/PID、接口和端点。Rockchip 厂商号及双向 Bulk 端点只用于筛选候选，不能证明型号或 Loader/MaskROM 状态。
3. 先拒绝授权，再重试并允许。确认记录了实际打开连接的结果和原始描述符。拔出后设备应消失，重插后重新检查权限。测试旋转屏幕、切换后台再返回，以及启动应用之前已插入设备的情况。
4. 对比两份日志，注明手机型号、Android 版本、M10 硬件/系统版本和接线方式。若反复掉线，换用带独立供电的 OTG Hub 交叉验证。不要把传输断开直接判定为固件故障。
