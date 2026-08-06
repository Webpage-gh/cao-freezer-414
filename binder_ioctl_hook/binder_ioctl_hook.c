/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * binder_ioctl_hook — 为内核 4.14 伪造 BINDER_FREEZE / BINDER_GET_FROZEN_INFO。
 *
 * 背景：此内核的 binder 驱动缺少 Android 的 binder 冻结补丁（ioctl 落入 default
 * 返回 -EINVAL）。Android 16 的 CachedAppOptimizer 在 getBinderFreezeInfo 失败时
 * 会直接杀死缓存进程。本模块让这两个 ioctl 返回"成功"，使 CAO 走完后续流程，
 * 真实冻结由 cgroupv2_freeze 模块的 cgroup.freeze 承担。
 */
#include <linux/kernel.h>
#include <linux/errno.h>
#include <linux/printk.h>
#include <linux/uaccess.h>
#include <linux/fs.h>

/* KPM SDK 无完整 ioctl.h：按 asm-generic/ioctl.h 的 ARM64 编码本地定义 */
#define _IOC_NRBITS 8
#define _IOC_TYPEBITS 8
#define _IOC_SIZEBITS 14
#define _IOC_DIRBITS 2
#define _IOC_NRSHIFT 0
#define _IOC_TYPESHIFT (_IOC_NRSHIFT + _IOC_NRBITS)
#define _IOC_SIZESHIFT (_IOC_TYPESHIFT + _IOC_TYPEBITS)
#define _IOC_DIRSHIFT (_IOC_SIZESHIFT + _IOC_SIZEBITS)
#define _IOC_NONE 0U
#define _IOC_WRITE 1U
#define _IOC_READ 2U
#define _IOC(dir, type, nr, size) \
    (((dir) << _IOC_DIRSHIFT) | ((type) << _IOC_TYPESHIFT) | \
     ((nr) << _IOC_NRSHIFT) | ((size) << _IOC_SIZESHIFT))
#define _IOWR(type, nr, size) _IOC(_IOC_READ | _IOC_WRITE, (type), (nr), (sizeof(size)))
#define _IOW(type, nr, size) _IOC(_IOC_WRITE, (type), (nr), (sizeof(size)))
#include <kpmodule.h>
#include <kputils.h>
#include <hook.h>

/* ---- 以下宏摘自 lzghzr/APatch_kpm 的 kpm_utils.h（GPL-2.0），内联以保持模块自包含 ---- */
#define lookup_name(func)                                  \
  func = (typeof(func))kallsyms_lookup_name(#func);        \
  pr_info("kernel function %s addr: %llx\n", #func, func); \
  if (!func)                                               \
    return -21;

#define hook_func(func, argv, before, after, udata)                         \
  if (!func)                                                                \
    return -22;                                                             \
  hook_err_t hook_err_##func = hook_wrap(func, argv, before, after, udata); \
  if (hook_err_##func) {                                                    \
    pr_err("hook %s error: %d\n", #func, hook_err_##func);                  \
    return -23;                                                             \
  } else {                                                                  \
    pr_info("hook %s success\n", #func);                                    \
  }

#define unhook_func(func)            \
  if (func && !is_bad_address(func)) \
    unhook(func);

KPM_NAME("binder_ioctl_hook");
KPM_VERSION("1.0");
KPM_LICENSE("GPL v2");
KPM_AUTHOR("Webpage");
KPM_DESCRIPTION("Fake BINDER_FREEZE / BINDER_GET_FROZEN_INFO for CAO on kernel 4.14");

/* 与高版本内核 binder.h 一致的结构体 */
struct binder_freeze_info {
    uint32_t pid;
    uint32_t enable;
    uint32_t timeout_ms;
};

struct binder_frozen_status_info {
    uint32_t pid;
    uint32_t sync_recv;
    uint32_t async_recv;
};

/* Android 16 的 binder.h: BINDER_FREEZE 是 _IOW（非 _IOWR），方向位不同 → ioctl 号不同。
 * 两个变体都拦截（_IOW = 0x4004620E，_IOWR = 0xC004620E） */
#define BINDER_FREEZE _IOW('b', 14, struct binder_freeze_info)
#define BINDER_FREEZE_LEGACY _IOWR('b', 14, struct binder_freeze_info)
#define BINDER_GET_FROZEN_INFO _IOWR('b', 15, struct binder_frozen_status_info)

/* 变量名必须与内核符号同名（lookup_name 宏用 #var 查 kallsyms） */
static long (*binder_ioctl)(struct file *filp, unsigned int cmd, unsigned long arg);

static void binder_ioctl_before(hook_fargs3_t *args, void *udata) {
    unsigned int cmd = (unsigned int)args->arg1;
    unsigned long arg = (unsigned long)args->arg2;

    if (cmd == BINDER_FREEZE || cmd == BINDER_FREEZE_LEGACY) {
        /* 假装成功：让 CAO 的 freezeBinder() 走完，后续靠 cgroup 冻结 */
        args->ret = 0;
        args->skip_origin = true;
        return;
    }

    if (cmd == BINDER_GET_FROZEN_INFO) {
        /* 结构体清零：sync_recv=0 / async_recv=0，CAO 判定无挂起事务。
         * 用 sttr（非特权存取）写用户内存：不受 PAN/UAO 限制，
         * 不依赖 kallsyms 里可能缺失的 copy_to_user 符号。 */
        unsigned long a = (unsigned long)arg;

        /* 用户地址范围检查（4.14 arm64 TASK_SIZE，防越界写） */
        if (a >= 0x100000000000UL ||
            a + sizeof(struct binder_frozen_status_info) > 0x100000000000UL) {
            args->ret = -EFAULT;
            args->skip_origin = true;
            return;
        }

        asm volatile("sttr wzr, [%0]" :: "r"(a) : "memory");
        asm volatile("sttr wzr, [%0]" :: "r"(a + 4) : "memory");
        asm volatile("sttr wzr, [%0]" :: "r"(a + 8) : "memory");
        args->ret = 0;
        args->skip_origin = true;
    }
}

static long hook_init(const char *args, const char *event, void *__user reserved) {
    lookup_name(binder_ioctl);
    if (!binder_ioctl)
        return -ENOENT;

    hook_func(binder_ioctl, 3, binder_ioctl_before, NULL, NULL);
    return 0;
}

static long hook_exit(void *__user reserved) {
    if (binder_ioctl)
        unhook_func(binder_ioctl);
    return 0;
}

KPM_INIT(hook_init);
KPM_EXIT(hook_exit);
