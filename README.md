# CAO Freezer 414 — 在 kernel 4.14 上激活 Android 16 的 CachedAppOptimizer

在缺少 cgroup v2 freezer 与 binder freeze 补丁的 4.14 内核（如 MT6833 / openela 系）上，恢复
Android 16 (LineageOS 23) 的 CAO 冻结与内存压缩能力，解决"后台应用被频繁杀死"问题。

**实测效果**（运行 4.9 小时）：ZRAM 利用率 3-26% → 48%，`Apps frozen: 60+`，误杀归零，无 ANR。

## 问题根源（三层）

1. **内核无 cgroup v2 freezer** → CAO 的 `isFreezerSupported()` 原生检查失败
2. **内核 binder 驱动无 `BINDER_FREEZE` / `BINDER_GET_FROZEN_INFO`**（漏 cherry-pick，ioctl 落入
   default 返回 EINVAL）→ CAO 的 `getBinderFreezeInfo` 抛异常 → **"Unable to freeze binder
   interface" 杀死所有缓存进程**
3. libprocessgroup 启动时按内核控制器列表标记 freezer"未挂载" → 原生 cgroup 写路径不可用

## 方案（三件套）

### 1. `binder_ioctl_hook/` — KPM（KernelPatch Module）· GPL-2.0

hook 内核 `binder_ioctl`，伪造两个缺失的 ioctl：

| ioctl | 处理 |
|---|---|
| `BINDER_FREEZE` | 返回 0（假装成功） |
| `BINDER_GET_FROZEN_INFO` | 用 `sttr`（ARM64 非特权存取）向用户内存写零结构体 + 返回 0 |

**关键坑**：Android 16 的 binder.h 中 `BINDER_FREEZE` 是 `_IOW`（非 `_IOWR`）——ioctl 号编码了
方向位（`0x4004620E` vs `0xC004620E`），两个变体都要拦截。

**构建**（不能用 aarch64 GCC——其 MOVW_UABS 重定位 type 261 会导致 KPM 加载器报 overflow）：

```bash
# 先准备 KernelPatch KPM SDK（提供 kpmodule.h/kputils.h 等头文件）：
git clone https://github.com/lzghzr/APatch_kpm --recurse-submodules
# 将本仓库的 binder_ioctl_hook/ 放入 APatch_kpm/ 下，或显式指定 SDK 路径：
cd binder_ioctl_hook
make CC="clang --target=aarch64-linux-gnu" KP_DIR=/path/to/KernelPatch
```

**安装**：KPatch Next 运行时加载，或放入 `/data/adb/kp-next/kpm/` 开机自动加载。

### 2. `FreezerBridge/` — LSPosed 模块 · Apache-2.0

在 system_server 内桥接 CAO 与内核：

| Hook | 作用 |
|---|---|
| `Freezer.isFreezerSupported()` → true | 绕过 libprocessgroup 控制器可用性门卫 |
| `Process.setProcessFrozen(pid, uid, frozen)` | 解析 `/proc/<pid>/cgroup` 直写 `<路径>/cgroup.freeze`（真实冻结由 cgroupv2_freeze KPM 执行） |
| `Process.freezeCgroupUid()` 跳过 | uid 级冻结会冻住整 uid 导致死机，已禁用 |

**关键坑**：procfs 文件的 `File.length()` 恒为 0——必须流式读取，否则永远"找不到文件"。

**前置**：`cgroupv2_freeze.kpm`（lzghzr/APatch_kpm）提供 cgroup.freeze 文件与
JOBCTL_TRAP_FREEZE 冻结机制。

**构建**（无 Gradle，纯命令行：ecj + d8 + aapt2 + apksigner）：

```bash
cd FreezerBridge
./build.sh          # 产物 out/FreezerBridge.apk（Xposed API 桩类只编译不打包）
```

**安装**：`adb install` → LSPosed 管理器启用 → 作用域勾选"系统框架" → 重启 →
`adb shell settings put global cached_apps_freezer enabled`

### 3. 可选内核配置：`CONFIG_KALLSYMS_BASE_RELATIVE=y`

kptools（KernelPatch 打补丁工具）对 openela 4.14 的 kallsyms 绝对地址表解析失败（重定位
mismatch 污染），开启相对偏移编码后 kptools 走成熟路径。运行时无影响，仅为工具链兼容。

## 调试历程与洞见

- `docs/最终方案.md` — 完整的三层根因、踩坑记录（LSPosed 薄包装方法被 ART 内联、
  procfs 长度陷阱、KPM 重定位类型、`_IOW` vs `_IOWR` 等）
- `docs/CAO_cgroup_v1_可行性分析.md` — cgroup v1 桥接路线的可行性分析（最终否决）

## 已知权衡

- binder 冻结被伪造 → 无真实 binder 层冻结，同步调用冻结中的缓存进程有理论 ANR 风险
  （实测未出现；CAO 按需解冻 + binder 超时兜底）
- lmkd 无冻结感知（此构建）→ 极端内存压力下 lmkd 仍可能按 oom_adj 杀冻结进程
- 终极正解是内核 backport cgroup v2 freezer（主线 commit `76f969e8`），可让 LSPosed 模块退役

## 许可

- `binder_ioctl_hook/` — GPL-2.0
- `FreezerBridge/` — Apache-2.0
- `docs/` — CC-BY-4.0
