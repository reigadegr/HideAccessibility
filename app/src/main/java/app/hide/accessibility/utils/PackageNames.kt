/*
 * Copyright (C) 2026 yuuki324 <https://github.com/yuuki324/HideAccessibility>
 * Copyright (C) Nitsuya <https://github.com/Nitsuya/DoNotTryAccessibility>
 *
 * This file is part of HideAccessibility, a port of DoNotTryAccessibility.
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with this
 * program. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.hide.accessibility.utils

import android.os.Binder
import android.os.IBinder
import app.hide.accessibility.Const
import app.hide.accessibility.hook.ModuleLog
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 把 Binder 调用方 UID 翻译成包名。
 *
 * 这是在 system_server 进程里跑的，三条可行路径（都不需要 Context），按可靠性排序：
 *
 *  1. `ServiceManager.getService("package")` → `IPackageManager$Stub.asInterface()`。
 *     唯一一条**不依赖 ActivityThread 是否初始化**的路，也是 system_server 里最稳的。
 *  2. `android.app.AppGlobals.getPackageManager()`（内部就是 ActivityThread 的同名方法）。
 *  3. `android.app.ActivityThread.getPackageManager()`。
 *
 * 2、3 在 `onSystemServerStarting` 阶段必然失败：那时 PMS 还没注册到 ServiceManager，
 * `getPackageManager()` 拿到 null binder、`asInterface(null)` 得到 null，于是被缓存成
 * "解析不可用"，整个模块对所有应用都不再拦截。所以 1 必须排在最前，而且解析必须是
 * **惰性的**——第一次真正有应用来问的时候，PMS 早就起来了。
 *
 * 三个类都是 hidden API，编译期 android.jar 里没有，只能按类名反射拿。
 *
 * 用 `getPackagesForUid()` 而不是只靠 `getNameForUid()`：
 *  - 后者对共享 UID（`sharedUserId`、系统应用）可能返回 null 或只返回其中一个包名；
 *  - 前者返回 `String[]`，能覆盖"该 UID 下的所有包"，判断隐藏列表时不会漏。
 * 前者拿不到时仍会退回后者，避免个别 UID 完全解析不出来。
 */
object PackageNames {

    private const val TAG = "${Const.TAG}.PackageNames"

    /** 解析结果缓存的有效期：安装/卸载后最多 3 秒内自愈，避免缓存脏数据 */
    private const val CACHE_TTL_MS = 3_000L

    /** 解析失败时的告警间隔：解析是每次调用都重试的，不节流会把日志刷爆 */
    private const val WARN_INTERVAL_MS = 10_000L

    /** `UserHandle.PER_USER_RANGE`：一个用户占用的 UID 数量，取不到时按 100000 兜底 */
    private const val DEFAULT_PER_USER_RANGE = 100000

    private class Entry(val packages: Array<String>, val at: Long)

    private val cache = ConcurrentHashMap<Int, Entry>()

    @Volatile
    private var holder: Any? = null

    @Volatile
    private var getPackagesForUid: Method? = null

    @Volatile
    private var getNameForUid: Method? = null

    @Volatile
    private var lastWarnAt = 0L

    /** 解析通道是否可用，用于 logcat 诊断 */
    @Volatile
    var resolutionPath: String = "unresolved"
        private set

    /** 最近一次解析失败的原因，用于 logcat 诊断 */
    @Volatile
    var lastError: String? = null
        private set

    private val perUserRange: Int by lazy {
        runCatching { Class.forName("android.os.UserHandle").getField("PER_USER_RANGE").getInt(null) }
            .getOrDefault(DEFAULT_PER_USER_RANGE)
    }

    /** 当前 Binder 事务的调用方包名列表；拿不到时返回空数组（调用方必须按"不拦截"处理） */
    fun callerPackages(): Array<String> {
        val uid = runCatching { Binder.getCallingUid() }.getOrNull() ?: return emptyArray()
        val appId = uid % perUserRange
        val now = System.currentTimeMillis()
        cache[appId]?.let { if (now - it.at < CACHE_TTL_MS) return it.packages }
        val resolved = resolve(appId) ?: return cache[appId]?.packages ?: emptyArray()
        cache[appId] = Entry(resolved, now)
        return resolved
    }

    /** 兼容用法：只要一个名字（诊断/日志用） */
    fun callerPackageName(): String? = callerPackages().firstOrNull()

    /** 安装/卸载/UID 复用后清缓存 */
    fun invalidate() {
        cache.clear()
    }

    /**
     * 主动初始化解析器，不等第一个应用请求。
     *
     * 注意：**开机阶段这次预热失败是正常的**（PMS 还没注册），它只是一条日志，不是终局。
     * 真正的解析发生在第一次有应用来问的时候，[packageManager] 每次都会重试，
     * 成功后把 [resolutionPath] 换成实际走通的那条路。
     */
    fun warmUp() {
        val started = resolutionPath
        val bound = packageManager()
        ModuleLog.i(
            TAG,
            "warmUp: path=$resolutionPath (was $started) " +
                (if (bound != null) "ok" else "not ready yet: ${lastError ?: "no error recorded"}"),
        )
    }

    /** 诊断读数 */
    fun debugSnapshot(): String =
        "resolver=$resolutionPath\ncachedUids=${cache.size}" + (lastError?.let { "\nlastError=$it" } ?: "")

    private fun resolve(appId: Int): Array<String>? {
        val (pm, method) = packageManager() ?: return null
        val viaPackages = runCatching {
            // 内部会做 Binder 调用；清掉 calling identity，免得受当前 Binder 事务的调用方身份干扰。
            val restored = Binder.clearCallingIdentity()
            try {
                @Suppress("UNCHECKED_CAST")
                method.invoke(pm, appId) as? Array<String>
            } finally {
                Binder.restoreCallingIdentity(restored)
            }
        }.onFailure { lastError = "getPackagesForUid($appId): $it" }.getOrNull()

        if (!viaPackages.isNullOrEmpty()) return viaPackages

        // 共享 UID / 系统 UID 上 getPackagesForUid 可能给空，退回单名解析
        val single = getNameForUid?.let { m ->
            runCatching {
                val restored = Binder.clearCallingIdentity()
                try {
                    m.invoke(pm, appId) as? String
                } finally {
                    Binder.restoreCallingIdentity(restored)
                }
            }.onFailure { lastError = "getNameForUid($appId): $it" }.getOrNull()
        }
        return single?.let { arrayOf(it) }
    }

    @Synchronized
    private fun packageManager(): Pair<Any, Method>? {
        val cachedMethod = getPackagesForUid
        val cachedHolder = holder
        if (cachedMethod != null && cachedHolder != null) return cachedHolder to cachedMethod

        // 1) ServiceManager 直取。system_server 里 PMS 一定注册在 "package" 上，
        //    这条不依赖 ActivityThread 是否已经 systemMain()，什么时候调用都成立。
        resolveFromServiceManager()?.let { return it }

        // 2) AppGlobals / ActivityThread：只在 PMS 已经就绪后才有值，留作兜底
        resolveHolder("android.app.AppGlobals")?.let { pm ->
            bind(pm, "AppGlobals.getPackageManager()")?.let { return pm to it }
        }
        resolveHolder("android.app.ActivityThread")?.let { pm ->
            bind(pm, "ActivityThread.getPackageManager()")?.let { return pm to it }
        }

        val now = System.currentTimeMillis()
        if (now - lastWarnAt > WARN_INTERVAL_MS) {
            lastWarnAt = now
            ModuleLog.w(TAG, "cannot resolve UID to package name yet; nothing will be hidden (${lastError ?: "-"})")
        }
        return null
    }

    /**
     * `ServiceManager.getService("package")` → `IPackageManager`。
     *
     * 这是 system_server 里唯一"随时可用"的入口：PMS 在 SystemServer 启动早期就注册了，
     * 而 ActivityThread 的静态字段要等 `systemMain()` 之后才有值。
     */
    private fun resolveFromServiceManager(): Pair<Any, Method>? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "package") as? IBinder
        if (binder == null) {
            lastError = "ServiceManager.getService(package) == null"
            return@runCatching null
        }
        val pm = Class.forName("android.content.pm.IPackageManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
        if (pm == null) {
            lastError = "IPackageManager.Stub.asInterface(package) == null"
            return@runCatching null
        }
        val method = bind(pm, "ServiceManager/#package") ?: return@runCatching null
        pm to method
    }.onFailure { lastError = "resolveFromServiceManager: $it" }.getOrNull()

    private fun resolveHolder(className: String): Any? {
        val result = runCatching {
            Class.forName(className).getMethod("getPackageManager").invoke(null)
        }
        val holder = result.getOrNull()
        // 失败原因只有一次写入的机会：反射抛了异常就记异常，正常返回 null
        // （早启动阶段 PMS 还没就绪）就记 "returned null"，两者都要能落到日志里
        if (holder == null) {
            lastError = "resolveHolder($className): ${result.exceptionOrNull() ?: "returned null"}"
        }
        return holder
    }

    /**
     * 绑定 `IPackageManager` 实例上的解析方法。
     *
     * 方法优先从**接口**找：`IPackageManager$Stub.asInterface()` 返回的是私有内部类
     * `Stub$Proxy` 的实例，直接 `pm.javaClass.getMethod(...)` 拿到的 Method 声明在私有类上，
     * 反射调用会 `IllegalAccessException`——这是这条通道最容易被忽略的坑。
     */
    private fun bind(pm: Any, via: String): Method? = runCatching {
        val iface = Class.forName("android.content.pm.IPackageManager")
        val packages = lookup(pm, iface, "getPackagesForUid")
        val name = runCatching { lookup(pm, iface, "getNameForUid") }.getOrNull()
        holder = pm
        getPackagesForUid = packages
        getNameForUid = name
        resolutionPath = via
        ModuleLog.i(TAG, "resolver ready via $via")
        packages
    }.onFailure { lastError = "bind($via): $it" }.getOrNull()

    private fun lookup(pm: Any, iface: Class<*>, name: String): Method {
        // 先在实例的具体类上找（有的实现会覆写），拿不到再退回接口
        runCatching { pm.javaClass.getMethod(name, Int::class.javaPrimitiveType) }
            .getOrNull()?.let { return it }
        return iface.getMethod(name, Int::class.javaPrimitiveType)
    }
}
