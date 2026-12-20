# UniFlash · Android 行空板 M10 烧录助手

[![Android](https://github.com/Greatgrap/UniFlash/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/Greatgrap/UniFlash/actions/workflows/android.yml)
[![Release](https://img.shields.io/github/v/release/Greatgrap/UniFlash)](https://github.com/Greatgrap/UniFlash/releases/latest)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue)](LICENSE)

**[下载正式签名 APK](https://github.com/Greatgrap/UniFlash/releases/latest)** · [发布与签名说明](docs/release.md) · [开发记录](docs/development-history.md)

手机通过 USB OTG 为行空板 M10 安装官方系统，无需 Root。首次从本地 Debug 包切换到正式签名包时，需要先卸载旧版应用（不会清除行空板或手机下载目录中的固件）。后续正式版使用同一证书签名，可直接升级。

Android 8.0+，手机需支持 OTG。**已在 Pixel 7a（Android 17）通过 OTG 将一块旧版五分区 M10 升级到官方 V0.5.0，重启后进入语言选择界面。** 这是 v0.4.11 的 16 KiB 混合校验实测；v0.4.12 的 64 KiB 优化尚待真机验证。高地址回读受限时，仅在当前连接通过设备端校验测试后才提供实验安装。

### 首次整板实测记录

- 设备：RK3308，30,535,680 个 512 B 扇区。六个系统分区、swap/overlayfs 旧签名清理、主备 GPT、IDB 均完成。主 GPT 与 IDB 最终回读通过，备份 GPT 使用设备端校验。
- USB 回读 28,552,192 B，设备端校验 7,990,166,016 B。合计 8,018,718,208 B，等于六段载荷 8,001,732,608 B + 签名清理 16,777,216 B + GPT/IDB 208,384 B。此统计不含首块测试的重复写入。
- 首块测试于 20:45:20 通过，Loader 于 21:44:49 断开，21:46:18 和 21:47:23 枚举到正常模式 USB 网卡 `0525:A4A2`。用户确认出现语言选择界面。日志未单独记录纯写入耗时。

## 烧录助手

1. 首次打开或清除数据后会出现引导页，之后可点右上角「使用指南」重看。在「烧录助手」选择[官方 V0.5.0 原始 7Z](https://download3.dfrobot.com.cn/unihiker/img/unihiker_v0.5.0.md5.19fd3bff3748a2eb92789d4eee8ea154.7z)，无需解压。应用校验整包 SHA-256，自动从同一个包提取 DDR 和 usbplug。支持持久授权的本地文件会在下次启动时重新校验。
2. 移除 TF 卡和外设，断电后按住板上的 Home 键接入手机，白屏后松开。助手在前台检测到唯一的 `2207:330E` 设备后会自动申请 USB 权限，已有权限则自动检查。点「加载引导程序」，重连后再次允许 USB 访问，即可检查芯片、容量、回读边界、主备 GPT、IDB 和目标分区布局。拒绝后不会循环弹窗，可在助手顶部手动重试。普通 USB 网卡、其他设备及多板连接不自动申请授权。
3. 若显示「暂停安装」，请复制日志。自动检查不改写存储。只有通过预检后才显示安装操作，确认安装会覆盖系统和用户文件，需要手机额外 9 GB 可用空间。

## v0.4.13 · 引导与自动授权

首次使用时按引导完成准备，之后在「烧录助手」内即可完成两次 USB 授权和设备检查。支持拒绝后手动重试，也可以从右上角重新打开指南。更新时请先确认没有正在进行的烧录任务。

### 写入批次与进度（自 v0.4.12 起）

参考 [rkdeveloptool 的 DEFAULT_RW_LBA](https://github.com/rockchip-linux/rkdeveloptool/blob/master/main.cpp)，使用最多 128 扇区（64 KiB）一批；首块正反测试与 rootfs 的前四批仍是 16 KiB。每批继续校验，错误即停。rootfs 写入命令数从 477760 降至 119443，不代表实际耗时缩短同样比例。已用稀疏文件验证分块覆盖，尚待真机测速。速度和剩余时间按已校验字节估算，不含首次开机。

## v0.4.11 · 设备端校验测试

V0.5.0 原包 Loader 实测返回能力 `37 0E 00 00 00 00 00 00`。Pixel 7a（Android 17）与 M10 在 v0.4.11 完成首块真机测试：`FF7E7450 → FE7E7450 → FF7E7450` 对应状态 `0 → 2 → 0`。第二次 CSW 末五字节为 `00 00 40 00 02`，第三次恢复成功。仅在第二次反向测试且状态为 2、签名和标签正确时兼容此长度字段。正常读写仍要求零 residue、状态 0。此次只验证了目标首块，不代表整板安装或启动通过。

仅对已经实测的边界特征查询 `READ_CAPABILITY`（0xAA，8 字节）。bit 10 代表 `LBAwrite Parity`，参考 M10 BSP 的 [f_rockusb.c](https://github.com/UNIHIKER/u-boot/blob/5b81de8d89b8a29a65e24f2d25ac10792713ab47/drivers/usb/gadget/f_rockusb.c) 与 [f_mass_storage.c](https://github.com/UNIHIKER/u-boot/blob/5b81de8d89b8a29a65e24f2d25ac10792713ab47/drivers/usb/gadget/f_mass_storage.c)。本次 V0.5.0 原包 RAM usbplug 已通过正反测试。

**「测试设备端校验 · 16 KiB」是真实写入**，仅供可清空的测试板。单独确认后，将同一份已经核对 SHA-256 的官方首块写入 LBA 1398784–1398815，最多三次。仅第二次故意改变校验字段（不改变数据）。预期有效 CSW 状态依次为 `0 → 2 → 0`；断开、超时、状态包损坏或错误校验值被接受均不算通过。测试不修改 GPT 或 IDB，不会自动安装。

实验安装需要再次明确确认，并在固件暂存后复测。低地址区逐块 USB 回读；高地址区使用 32 位加法校验（初值 0x55AA），不能替代独立 SHA-256 或逐字节比较。跨边界块拆分，零校验和不直接发送，记录两种验证方式的字节数。

## 工具与日志

可查看 USB 描述符、复制日志、比对目标首块、重新检查设备或完整模拟。选择「忘记已选固件」仅释放访问权限，不删除文件。单独分析其他 IMG / 7Z 不会替换安装来源。

### 历史排查记录

Pixel 7a、v0.4.9、V0.5.0 原包 usbplug 实测：LBA 65535 单读、跨界前半及复读一致；65536 单读全 CC，跨界后半却非全 CC。相同地址随请求范围返回不同结果，不能据此判定写入失败或备份 GPT 缺失。无需重复 USB 边界测试。

如 M10 仍能正常进入板载 Linux，先用 `lsblk` 确认承载 `/` 和 `/boot` 的 eMMC 整盘。本次旧版系统实测为 `/dev/mmcblk1`，不是分区 `/dev/mmcblk1p5`。在板上终端以 root 执行一次只读核验：

```sh
dd if=/dev/mmcblk1 bs=512 skip=1398784 count=32 | sha256sum
```

旧系统重启后读取的首块 SHA-256 为 `d9c608cb628d1a9d7909e161e34fdc674882459dd0ec7903e4b6cd1d7f5e7db0`，与 V0.5.0 目标首块一致。同一范围经 USB Loader 回读为全 CC。后续采用了上述混合校验方式。

## 构建与验证

使用 Android SDK Platform 37.1，设置 `ANDROID_HOME`，运行 `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`。输出 `app/build/outputs/apk/debug/app-debug.apk`。

可选环境变量：`UNIFLASH_V5_ARCHIVE` 指向官方 7Z，验证主流程；`UNIFLASH_V5`、`UNIFLASH_V4` 用于多 GB 完整分析；`UNIFLASH_INSTALL_TEST` 用临时文件模拟写入及回读，需约 17 GB 空间。配置后用 `--rerun-tasks` 重新运行测试。

`UNIFLASH_HEADER` 和 `UNIFLASH_PREFIX` 分别指向解压后 IMG 的前 1 MiB 和从字节偏移 174838196 开始的 16 KiB。两者用于模拟设备校验应答和混合校验地址测试，不连接 USB。

## 许可与致谢

UniFlash 源码按 [GPL-3.0](LICENSE) 开源。本项目为独立开发的第三方工具。官方固件及引导文件由用户另行获取，不随本仓库或 APK 分发。

参考 [UNIHIKER M10 BSP](https://github.com/UNIHIKER/unihikerM10-product-BSP)、[Rockchip rkdeveloptool](https://github.com/rockchip-linux/rkdeveloptool) 和 [UNIHIKER U-Boot](https://github.com/UNIHIKER/u-boot)。依赖 AndroidX / Compose、Kotlin、Apache Commons Compress 与 XZ for Java，各组件保留各自许可。
