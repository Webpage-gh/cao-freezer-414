package me.webpage.freezerbridge;

import android.os.Process;

import java.io.File;
import java.io.FileOutputStream;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * FreezerBridge — 为内核 4.14 + cgroupv2_freeze KPM 桥接 Android 16 CAO。
 *
 * 内核没有 cgroup v2 freezer 控制器（cgroup.controllers 只有 memory），libprocessgroup
 * 在启动时把 freezer 判定为"未挂载"，导致 CachedAppOptimizer 的 isFreezerSupported()
 * 返回 false、CAO 冻结被整体禁用。
 *
 * 本模块在 system_server 内：
 *  1) Freezer.isFreezerSupported() → true（绕过控制器可用性门卫）
 *  2) Process.setProcessFrozen() → 直接写 <进程 cgroup>/cgroup.freeze（由 KPM 执行真实冻结）
 *  3) Process.freezeCgroupUid()  → 直接写 uid 级 cgroup.freeze
 */
public class FreezerBridge implements IXposedHookLoadPackage {

    private static final String TAG = "FreezerBridge";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) return;

        XposedBridge.log(TAG + ": 加载于 system_server, 开始 hook");

        // ---- 0. 从 AMS.getFreezer() 的实例拿真实类，确保 hook 到 CAO 实际使用的类 ----
        try {
            XposedHelpers.findAndHookMethod("com.android.server.am.ActivityManagerService",
                    lpparam.classLoader, "getFreezer",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object freezer = param.getResult();
                            if (freezer == null) return;
                            Class<?> realClass = freezer.getClass();
                            XposedBridge.log(TAG + ": AMS.getFreezer() -> " + realClass.getName());
                            hookFreezerClass(realClass, lpparam.classLoader);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook AMS.getFreezer 失败: " + t);
        }

        // ---- 1. 门卫绕过：Freezer.isFreezerSupported() -> true ----
        try {
            XposedHelpers.findAndHookMethod("com.android.server.am.Freezer",
                    lpparam.classLoader, "isFreezerSupported",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": isFreezerSupported -> true (桥接)");
                            param.setResult(true);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook isFreezerSupported 失败: " + t);
        }

        // ---- 2. Process.setProcessFrozen(pid, uid, frozen) -> 直写 cgroup.freeze ----
        try {
            XposedHelpers.findAndHookMethod(Process.class, "setProcessFrozen",
                    int.class, int.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            int pid = (Integer) param.args[0];
                            int uid = (Integer) param.args[1];
                            boolean frozen = (Boolean) param.args[2];
                            writePidFreezeState(pid, uid, frozen);
                            param.setResult(null); // 成功：跳过原生实现
                        }
                    });
            XposedBridge.log(TAG + ": hook setProcessFrozen 完成");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook setProcessFrozen 失败: " + t);
        }

        // ---- 3. Freezer.freezeBinder(pid, frozen, timeout) -> 假装成功（内核 binder 不支持 BINDER_FREEZE，冻结全靠 cgroup/KPM） ----
        try {
            XposedHelpers.findAndHookMethod("com.android.server.am.Freezer",
                    lpparam.classLoader, "freezeBinder", int.class, boolean.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": freezeBinder(pid=" + param.args[0] + ", frozen=" + param.args[1] + ") -> 0");
                            param.setResult(0);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook freezeBinder 失败: " + t);
        }

        // ---- 4. Freezer.getBinderFreezeInfo(pid) -> 0（无挂起事务，避免"冻结期间同步事务→杀"误判） ----
        try {
            XposedHelpers.findAndHookMethod("com.android.server.am.Freezer",
                    lpparam.classLoader, "getBinderFreezeInfo", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": getBinderFreezeInfo(pid=" + param.args[0] + ") -> 0");
                            param.setResult(0);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook getBinderFreezeInfo 失败: " + t);
        }

        // ---- 5. Process.freezeCgroupUid(uid, frozen) -> 直接跳过（uid 级冻结曾冻住整 uid 导致死机） ----
        try {
            XposedHelpers.findAndHookMethod(Process.class, "freezeCgroupUid",
                    int.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": freezeCgroupUid 跳过 (uid=" + param.args[0] + ", frozen=" + param.args[1] + ")");
                            param.setResult(null);
                        }
                    });
            XposedBridge.log(TAG + ": hook freezeCgroupUid 完成(跳过模式)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook freezeCgroupUid 失败(可能不存在该方法, 忽略): " + t);
        }
    }

    /** 对 Freezer 实例的真实类安装冻结相关 hook（实例法，避免类名解析到错误副本） */
    private static void hookFreezerClass(Class<?> freezerClass, ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod(freezerClass, "isFreezerSupported",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": isFreezerSupported -> true (桥接)");
                            param.setResult(true);
                        }
                    });
            XposedBridge.log(TAG + ": hook isFreezerSupported(实例类) 完成");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook isFreezerSupported(实例类) 失败: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(freezerClass, "freezeBinder",
                    int.class, boolean.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": freezeBinder(pid=" + param.args[0] + ", frozen=" + param.args[1] + ") -> 0 (实例类)");
                            param.setResult(0);
                        }
                    });
            XposedBridge.log(TAG + ": hook freezeBinder(实例类) 完成");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook freezeBinder(实例类) 失败: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(freezerClass, "getBinderFreezeInfo", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + ": getBinderFreezeInfo(pid=" + param.args[0] + ") -> 0 (实例类)");
                            param.setResult(0);
                        }
                    });
            XposedBridge.log(TAG + ": hook getBinderFreezeInfo(实例类) 完成");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook getBinderFreezeInfo(实例类) 失败: " + t);
        }
    }

    /** 解析 /proc/<pid>/cgroup 的 v2 路径 -> /sys/fs/cgroup 下的绝对路径 */
    private static String cgroupDirOf(int pid) throws Exception {
        String content = readFile("/proc/" + pid + "/cgroup");
        for (String line : content.split("\n")) {
            if (line.startsWith("0::")) {
                String rel = line.substring(3).trim();
                if (rel.isEmpty()) return "/sys/fs/cgroup";
                return "/sys/fs/cgroup" + rel;
            }
        }
        return null;
    }

    /**
     * 写进程级冻结状态；仅 pid 级（uid 级冻结曾导致整 uid 进程被冻、系统死机，已移除）。
     * 重要：找不到文件时静默跳过、绝不抛异常 —— 抛 RuntimeException 会被 CAO 的外层
     * catch 捕获并触发"Unable to freeze binder interface"杀进程。
     */
    private static void writePidFreezeState(int pid, int uid, boolean frozen) throws Exception {
        String dir = cgroupDirOf(pid);
        if (dir != null) {
            String f = dir + "/cgroup.freeze";
            if (new File(f).exists()) {
                writeFile(f, frozen ? "1" : "0");
                XposedBridge.log(TAG + ": setProcessFrozen(pid=" + pid + ", frozen=" + frozen + ") 写入 " + f);
                return;
            }
        }
        XposedBridge.log(TAG + ": 跳过冻结 (无 cgroup.freeze 文件, pid=" + pid + ", uid=" + uid + ")");
    }

    /** 流式读取（procfs 文件 length() 恒为 0，不能依赖 File.length()） */
    private static String readFile(String path) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(path);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(256);
            byte[] buf = new byte[256];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    private static void writeFile(String path, String value) throws Exception {
        FileOutputStream out = new FileOutputStream(path);
        try {
            out.write(value.getBytes("UTF-8"));
            out.flush();
        } finally {
            out.close();
        }
    }
}
