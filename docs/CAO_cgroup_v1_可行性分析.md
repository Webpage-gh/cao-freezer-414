# CAO "接活" 可行性分析 — cgroup v1 桥接 vs 内核 v2 backport

日期：2026-08-05 · 设备：everpal (MT6833/Dimensity 700) · 内核 4.14.356-openela-rc1 · LineageOS 23 (Android 16, API 36)

## 一、设备与构建事实（全部实测）

### 内核
| 项目 | 结果 |
|---|---|
| 运行内核 | `4.14.356-openela-rc1`（用户自编译，2026-07-16），binder 走 binderfs |
| ROM 原厂内核 | `4.14.356-openela-rc1-Canary-ga1d7b761a1a7`（开发者 2025-10-23，从 payload.bin 提取验证） |
| v2 控制器 | 仅 `memory`（`cgroup.controllers`）→ **无 v2 freezer** |
| v1 freezer | `CONFIG_CGROUP_FREEZER=y`，`/proc/cgroups` 显示 enabled，**未挂载**（hierarchy 0） |
| ROM 内核 freezer | 标准 v1（字符串 `FROZEN/THAWED/FREEZING` + `state/self_freezing/parent_freezing` 齐全），**无 `cgroup.freeze` 字符串 → 开发者没有 backport v2 freezer** |
| PSI | `CONFIG_PSI=y` |
| 进程回收 | `CONFIG_PROCESS_RECLAIM`（`mm/Kconfig:783`，`fs/proc/base.c:3034`），`/proc/1/reclaim` 存在 → **compaction 的内核接口可用** |
| 本地源码 | `/home/webpage/kernel_xiaomi_mt6833` = 4.14.356-openela-rc1，`kernel/cgroup/` 为干净上游布局（无 MTK 改动文件），`everpal_defconfig` 存在 |

### cgroup 布局（hybrid）
- v2: `/sys/fs/cgroup`（仅 memory），应用在 `0::/apps/uid_<uid>/pid_<pid>`（有 uid/pid 目录结构！）
- v1: `/dev/cpuctl`(cpu)、`/dev/cpuset`(cpuset,noprefix,cpuset_v2_mode)、`/dev/stune`(schedtune)、`/dev/blkio`
- 应用 cgroup 归属：`4:schedtune:/top-app 3:cpuset:/restricted 2:cpu:/ 1:blkio:/ 0::/apps/uid_10122/pid_2451`

### framework（从设备 services.jar 反编译，开发者深度修改过 CAO）
- `cgroups.json`：**Cgroups2 里声明了 `freezer` 控制器（Path "."）**，但内核提供不了 → libprocessgroup 的 `FreezerState` 属性路径（`/sys/fs/cgroup/apps/uid_*/pid_*/cgroup.freeze`）不存在
- `Freezer.java`：封装 `nativeIsFreezerSupported()` / `nativeFreezeBinder()`（binder ioctl）/ `Process.setProcessFrozen`（cgroup）
- CAO 启用条件（`CachedAppOptimizer.updateUseFreezer`，行 612）：`mUseFreezer = mFreezer.isFreezerSupported()` → **native 检查失败 → `use_freezer=false`（dumpsys 实测）**
- 冻结流程：binder freeze（`freezeBinder`）+ cgroup freeze（`setProcessFrozen`），cgroup 抛异常则冻结失败
- **compaction 链式依赖冻结**：`onProcessFrozen`（行 1039）→ `compactApp(FULL, APP)` → 只有冻结成功才会压缩 → 冻结禁用 → 永不压缩（与 ZRAM 3-26% 观测一致）
- OomAdjuster 冻结调度：`updateAppFreezeStateLSP`（行 5603 起），全部被 `useFreezer()` 门控
- 有 binder-freeze 全套配置（`freeze_binder_*` DeviceConfig 键）——开发者预期 binder 冻结可用，只差 cgroup 侧
- lmkd（/system/bin/lmkd，Android 36 ELF，实测字符串）：**无任何 frozen/freezer 感知**——纯 oom_score_adj/PSI 判定，冻结不提供 LMKD 保护

### 因果链（完整闭环）
```
内核无 v2 freezer → cgroup.freeze 不存在 → FreezerState 属性不可解析
→ nativeIsFreezerSupported()=false → mUseFreezer=false（实测 use_freezer=false）
→ OomAdjuster 不调度冻结 → 无 binder freeze、无 cgroup freeze
→ onProcessFrozen 永不触发 → 无 compaction（ZRAM 空转）
→ 缓存进程保持活跃：CPU 消耗、PSI 噪声、oom_adj 抖动
→ lmkd（冻结盲、PSI 驱动）激进误杀
```

## 二、两条路线的可行性结论

### 路线 A：内核 backport cgroup v2 freezer（推荐）
- **内容**：4.19 的 v2 freezer（`kernel/cgroup/freezer.c` 重写 ~500 行 + `cgroup.c` 加 `cgroup.freeze` base file ~100 行 + `include/linux/cgroup.h`），CAF 4.14 内核（sdm660/sdm845 等）早已移植，有成熟补丁可参考
- **条件完全具备**：用户自编译内核（openela-rc1 就是自己编的）、`kernel/cgroup/` 无 MTK 冲突、CONFIG_CGROUP_FREEZER 已开、CONFIG_PROCESS_RECLAIM 已开
- **效果**：零框架改动，全套原生恢复——cgroups.json 已声明 freezer 于 Cgroups2（ROM 开发者按 v2 预期构建的！），内核一提供，`isFreezerSupported()` 自动为 true，冻结 + compaction + uid 冻结全部激活，binder 冻结协同正常，SELinux 无新问题
- **工作量**：1-2 天（含编译）；风险中等（核心 cgroup 改动，但特性成熟、范围封闭）

### 路线 B：用户态 v1 桥接（用户原方案，可行但结构性更弱）
- **可行**：v1 freezer 模块可挂载（内核已支持）；CAO 的 cgroup 侧只有 `Process.setProcessFrozen` 一个 Java 入口，可被 LSPosed hook
- **需要**：① hook `Freezer.isFreezerSupported()` → true；② hook `Process.setProcessFrozen(pid, uid, frozen)` → 改写 `/dev/freezer/frozen|cgroup.procs`（FROZEN）或 `unfrozen`（THAWED）；③ SELinux 放行 system_server 写 /dev/freezer（magiskpolicy）；④ 处理 `freezeCgroupUid` JNI（v2-only，若被调用需同样 hook）
- **结构性弱点**：
  1. lmkd 冻结盲 → 冻结不提供任何 LMKD 保护（v1 下 `/proc/pid/status` 无 `freezer_state` 字段，且此 lmkd 根本不查）
  2. compaction 会随冻结恢复（onProcessFrozen 触发，/proc/pid/reclaim 可用）——这是 v1 路线的主要实际收益
  3. v1 语义差异（FROZEN/THAWED vs 1/0、pid 迁移）全部要 Java 层兜底
- **工作量**：1-2 天（LSPosed + SELinux + 测试），但收益上限低于路线 A

## 三、建议

**走路线 A**。理由：
1. ROM 的 cgroups.json 已按 v2 预期配置 → 内核补齐后零框架改动全链路激活
2. 用户本来就维护自编译内核（openela-rc1），backport 是顺势而为
3. v1 桥接无法解决 lmkd 冻结盲的问题，冻结的"保命"效果打折，只能拿回 CPU/电池/压缩收益

路线 B 保留为"不想碰内核"时的备胎。

### 附：与 LMKD 误杀的协同
freezer 恢复后：缓存进程不再自我唤醒 → oom_adj 稳定 + PSI 噪声下降 + RSS 被压缩进 ZRAM → 误杀概率自然下降（这正是 Gemini 分析中 CAO 缺失连锁反应的逆向）。已生效的 performace 模块属性（kill_heaviest_task=false、downgrade_pressure=90、stall_limit_critical=100）继续保留。若误杀仍在，再考虑 `ro.lmk.use_psi=false` 或动态 oom_adj Hook（与 freezer 路线正交，不冲突）。

## 附：验证过的关键证据清单
- [x] 运行内核 v2 控制器仅 memory（设备实测）
- [x] ROM 原厂内核无 v2 freezer（payload.bin → boot → kernel 字符串验证）
- [x] cgroups.json 声明 freezer 于 Cgroups2（设备实测）
- [x] `use_freezer=false`（dumpsys 实测）
- [x] OomAdjuster 冻结调度全被 useFreezer() 门控（反编译）
- [x] compaction 链式依赖冻结 onProcessFrozen（反编译）
- [x] /proc/1/reclaim 存在（设备实测）
- [x] lmkd 无冻结感知（二进制字符串验证）
- [x] 本地源码 = 干净 4.14.356 + PROCESS_RECLAIM（源码验证）
