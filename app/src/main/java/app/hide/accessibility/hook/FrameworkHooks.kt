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

package app.hide.accessibility.hook

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.BaseBundle
import android.os.Bundle
import android.os.Parcel
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import app.hide.accessibility.Const
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.PackageNames
import java.lang.reflect.Executable
import java.util.concurrent.atomic.AtomicInteger

/**
 * 真正做拦截的地方：system_server 进程内的 framework hook。
 *
 * 拦截点只有三个——都是"应用自己去问系统：我这儿开了无障碍吗？"的入口：
 *
 *  1. `AccessibilityManagerService#addClient(IAccessibilityManagerClient, int)`
 *     应用进程第一次用 `AccessibilityManager` 时会注册一个 client，拿到的 long 是
 *     "你该看到的状态位掩码"。返回 0 等于告诉它：无障碍没开、也没有服务在跑。
 *  2. `AccessibilityManagerService#getEnabledAccessibilityServiceList(int, int)`
 *     直接返回空列表。
 *  3. `ContentProvider$Transport#call(..., "settings", "GET_secure", key, ...)`
 *     应用通过 `Settings.Secure.getString(ENABLED_ACCESSIBILITY_SERVICES/ACCESSIBILITY_ENABLED)`
 *     读设置时，把返回值改掉（只对 `_secure` 命名空间、只对这两个 key、只对被隐藏的调用方）。
 *
 * 判断"是否隐藏"一律看 `Binder.getCallingUid()` 对应的包名 —— 也就是"谁在问，就只对谁返回虚假状态"，
 * 系统自己的无障碍服务、其他未被勾选的应用完全不受影响。
 *
 * 稳定性约定：每个 hook 体都自己吞异常并回落到原实现。system_server 里抛出去一个异常
 * 可能直接带走整个系统进程，代价远大于"这次没拦成"。
 */
class FrameworkHooks(
    private val module: XposedModule,
    private val classLoader: ClassLoader,
) {

    private val tag = "${Const.TAG}.Hooks"

    /** GET_secure 的探测日志只打前 3 条，避免刷 log */
    private val probeBudget = AtomicInteger(3)

    /**
     * hook 体是否真的被调用过的心跳计数。
     *
     * "装上了"和"被执行了"是两件事：`module.hook()` 返回成功只说明框架接受了这次注册，
     * 目标方法有没有走到我们的代码里，只能看它有没有被执行。日志里只出现 `hooked ...`
     * 而没有任何命中记录时，这两种情况看起来完全一样。
     *
     * 因此每个 hook 体入口都记一条（各限前几条），把"没装"和"装了但没被调用"分开。
     */
    private val addClientBudget = AtomicInteger(5)
    private val serviceListBudget = AtomicInteger(5)
    private val transportBudget = AtomicInteger(8)
    private val providerBudget = AtomicInteger(8)
    private val txnBudget = AtomicInteger(12)

    /**
     * hook 安装结果，一行一条（分号分隔）。
     *
     * 只写日志的话，模块 App 想看"system_server 里到底装上了什么"就只能靠 root 读 logcat；
     * 自检探针把它一并回传（见 [probeBundle]），界面上就能直接看到。
     */
    @Volatile
    private var installedNote = "not installed"

    /** 装上 hook，并返回一份人类可读的安装结果（写进 logcat 诊断日志） */
    fun install(): String {
        val a11y = hookAccessibilityManagerService()
        val txn = hookAccessibilityTransactions()
        val transport = hookContentProviderTransport()
        val probe = hookDumpProbe()

        // 关键诊断：如果这里解析到的类不是 system_server 真正在用的那一份
        // （classloader 不同 = 两份类），hook 会挂在没人执行的副本上，
        // 表现就是"注册成功但永不触发"。
        logLoader(findClass("android.content.ContentProvider\$Transport"))

        // 反优化必须放在挂完 hook 之后：框架会在 hook 生效时把目标标记为"不可优化"，
        // 此时再退回解释执行，才不会被下一次 JIT 立刻编译回去。
        deoptimizeCallers()

        val note = "accessibility=$a11y\ntxn=$txn\ntransport=$transport\ndump=$probe"
        installedNote = note.replace('\n', ';')
        return note
    }

    private fun logLoader(clazz: Class<*>?) {
        if (clazz == null) return
        val system = ClassLoader.getSystemClassLoader()
        ModuleLog.i(
            tag,
            "loader(${clazz.simpleName})=${clazz.classLoader?.javaClass?.simpleName}" +
                "@${Integer.toHexString(System.identityHashCode(clazz.classLoader))} " +
                "system@${Integer.toHexString(System.identityHashCode(system))} same=${clazz.classLoader === system}",
        )
    }

    /**
     * 设置读取的真正拦截点：`SettingsProvider#call(String, String, Bundle)`。
     *
     * 为什么在 `ContentProvider$Transport#call` 之外再挂这一层：Transport 是 binder 外壳，
     * 由 `ContentProviderNative.onTransact` 直接调用，很容易被内联；而 SettingsProvider#call
     * 是 provider 自己的实现、体量大不会被内联，且**所有** `GET_secure` 读取最终都要经过它
     * （包括 system_server 内部对本地 provider 的直调）。
     *
     * 它只能在 provider 真正加载时挂：system_server 是 multi-threaded provider 宿主，
     * `com.android.providers.settings` 作为一个"包"被加载时才拿到它自己的 classloader，
     * 早于这个时点 `Class.forName` 可能解析到另一份类，hook 会挂在没人用的那份上。
     */
    fun installSettingsProvider(classLoader: ClassLoader): String {
        val clazz = runCatching { Class.forName(SETTINGS_PROVIDER_CLASS, false, classLoader) }.getOrNull()
        if (clazz == null) {
            ModuleLog.e(tag, "SettingsProvider not found; settings hook NOT installed")
            return "SettingsProvider: class not found"
        }
        val match = clazz.declaredMethods.firstOrNull {
            it.name == "call" && it.parameterCount == 3 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == String::class.java &&
                it.parameterTypes[2] == Bundle::class.java
        }
        if (match == null) {
            ModuleLog.e(
                tag,
                "SettingsProvider#call not found; candidates: " +
                    clazz.declaredMethods.filter { it.name == "call" }.joinToString { signatureOf(it) },
            )
            return "SettingsProvider: call MISSING"
        }
        // provider 的 call 本来就是会抛业务异常的正常入口（没权限的 key、未知 method），
        // 把每个都当成"hook 出错"记 error 会把真正的失败淹没掉。
        val ok = hookExecutable(match, logBodyFailure = false) { chain -> onProviderCall(chain) }
        return if (ok) "SettingsProvider#call ok" else "SettingsProvider#call FAILED"
    }

    // ------------------------------------------------------------ AccessibilityManagerService

    /**
     * 已经挂过 hook 的 AMS 类，避免重复挂（运行时补挂可能触发多次）。
     *
     * 这里用类对象本身做键：同一个进程里可能同时存在"LSPosed 加载的副本"和
     * "system_server 真正在用的那份"，两者是不同的 Class，必须分开记。
     */
    private val hookedAmsClasses = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>(),
    )

    @Volatile
    private var amsHookSettled = false

    /**
     * 解析 AMS 类。
     *
     * **必须优先用 `ClassLoader.getSystemClassLoader()`**：日志里量到
     * `param.classLoader` 是一个独立的 PathClassLoader，和 system_server 真正跑代码用的
     * 那个不是同一个实例。同一个类名在两边各有一份 Class，hook 挂在副本上就会
     * "注册成功、deoptimize 成功、永远不触发"。
     *
     * 这也解释了为什么 `SettingsProvider#call` 能生效：它是用 `onPackageLoaded` 给的
     * provider 自己的 loader 挂的，天然是正确的那一份。
     */
    private fun findAmsClass(): Class<*>? {
        val system = ClassLoader.getSystemClassLoader()
        val viaSystem = runCatching { Class.forName(AMS_CLASS, false, system) }.getOrNull()
        if (viaSystem != null) {
            logLoader(viaSystem)
            return viaSystem
        }
        return findClass(AMS_CLASS)?.also { logLoader(it) }
    }

    /**
     * 运行时补挂：从 `ServiceManager` 拿到 AMS 的**实例**，按它真实的类挂钩。
     *
     * 这是最可靠的一条——不管类是从哪个 loader 出来的、ColorOS 有没有再套一层子类，
     * 实例的 `javaClass` 就是运行时真正执行 `addClient` 的那一份。
     * 由第一次 `SettingsProvider#call` 触发（那时系统服务都已经注册完了）。
     */
    private fun ensureAmsHooksFromRuntime() {
        if (amsHookSettled) return
        val binder = runCatching {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "accessibility") as? android.os.IBinder
        }.getOrNull() ?: return

        val clazz = binder.javaClass
        amsHookSettled = true
        ModuleLog.i(tag, "AMS runtime class=${clazz.name} loader=${clazz.classLoader?.javaClass?.simpleName}")
        val result = installAccessibilityHooks(clazz)
        ModuleLog.i(tag, "runtime AMS hooks: $result")
        installedNote = "$installedNote;runtimeAms=$result"
    }

    private fun hookAccessibilityManagerService(): String {
        val clazz = findAmsClass()
        if (clazz == null) {
            ModuleLog.e(tag, "AccessibilityManagerService not found; hooks NOT installed")
            return "AMS: class not found"
        }
        return installAccessibilityHooks(clazz)
    }

    private fun installAccessibilityHooks(clazz: Class<*>): String {
        if (!hookedAmsClasses.add(clazz)) return "already hooked"
        val results = mutableListOf<String>()

        // addClient(IAccessibilityManagerClient client, int userId) -> long
        results += hookMethod(
            clazz, "addClient",
            paramCount = 2,
            accept = { types -> types[0].name == "android.view.accessibility.IAccessibilityManagerClient" && isInt(types[1]) },
        ) { chain ->
            if (bump(addClientBudget)) {
                ModuleLog.i(tag, "addClient entered: uid=${runCatching { android.os.Binder.getCallingUid() }.getOrNull()}")
            }
            val caller = blockedCallerOrNull()
            if (caller != null) {
                Diagnostics.reportFirstHit(caller, "addClient")
                ModuleLog.i(tag, "masked for $caller: addClient -> 0L")
                0L
            } else {
                chain.proceed()
            }
        }

        // getEnabledAccessibilityServiceList(int feedbackType, int userId) -> List<AccessibilityServiceInfo>
        results += hookMethod(
            clazz, "getEnabledAccessibilityServiceList",
            paramCount = 2,
            accept = { types -> isInt(types[0]) && isInt(types[1]) },
        ) { chain ->
            if (bump(serviceListBudget)) {
                ModuleLog.i(tag, "getEnabledAccessibilityServiceList entered: uid=${runCatching { android.os.Binder.getCallingUid() }.getOrNull()}")
            }
            val caller = blockedCallerOrNull()
            if (caller != null) {
                Diagnostics.reportFirstHit(caller, "getEnabledAccessibilityServiceList")
                ModuleLog.i(tag, "masked for $caller: getEnabledAccessibilityServiceList -> []")
                emptyList<AccessibilityServiceInfo>()
            } else {
                chain.proceed()
            }
        }
        return results.joinToString(",")
    }

    // ------------------------------------------------------------ Binder 事务层（真正生效的一层）

    /**
     * 拦截 `IAccessibilityManager$Stub#onTransact`——所有无障碍查询的必经入口。
     *
     * 为什么不是 `AccessibilityManagerService#addClient`：那是被 AOT 编译好的 binder 分发
     * 代码直接 `invoke-virtual` 调用的**被调用方**，编译期一旦把它内联进 `onTransact`，
     * 挂在它身上的 hook 就永远看不到调用。这台机器上实测正是如此：同一个类里 `dump` 的
     * hook 能命中，`addClient` 却 0 次，而 `dumpsys accessibility` 的客户端列表里明明有
     * 被隐藏的应用——说明调用发生了、hook 没被走到。
     *
     * `onTransact` 自己由 native 侧的 `Binder.execTransact` 经 JNI 调进来，走的是方法
     * entrypoint，替换它一定生效。所以这里直接截断整笔事务：不调用 AMS，自己写回
     * "无障碍没开、没有任何服务"的应答。
     *
     * 事务号从 Stub 的 `TRANSACTION_*` 静态字段读，不写死数值（ROM 改了顺序也不会错）。
     */
    private fun hookAccessibilityTransactions(): String {
        val stub = findClass(A11Y_STUB_CLASS)
        if (stub == null) {
            ModuleLog.e(tag, "$A11Y_STUB_CLASS not found; transaction hook NOT installed")
            return "Stub: class not found"
        }
        val onTransact = stub.declaredMethods.firstOrNull {
            it.name == "onTransact" && it.parameterCount == 4 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1].name == "android.os.Parcel" &&
                it.parameterTypes[2].name == "android.os.Parcel"
        }
        if (onTransact == null) {
            ModuleLog.e(
                tag,
                "onTransact not found; candidates: " +
                    stub.declaredMethods.filter { it.name == "onTransact" }.joinToString { signatureOf(it) },
            )
            return "Stub: onTransact MISSING"
        }

        val all = transactionCodes(stub)
        ModuleLog.i(
            tag,
            "a11y transaction codes: " + all.entries.joinToString { "${it.value}->${it.key}" },
        )

        // code -> 应答里的结果是 long（addClient）还是空列表（两个 list 接口）
        val codes = LinkedHashMap<Int, Boolean>()
        fun put(name: String, returnsLong: Boolean) {
            val code = all[name]
            if (code == null) {
                ModuleLog.w(tag, "no TRANSACTION_$name in $A11Y_STUB_CLASS")
            } else {
                codes[code] = returnsLong
            }
        }
        put("addClient", true)
        put("getEnabledAccessibilityServiceList", false)
        // `getInstalledAccessibilityServiceList` 不在这里截断：它返回的是 ParceledListSlice，
        // 写个 0 等于给调用方一个 null，应用侧 `slice.getList()` 会直接 NPE。
        // 而且"已安装"与"已启用"是两件事——实测把 Scene 的服务停用（包仍装着）后
        // Luna 就判定为可信环境，说明它看的是启用态，不是安装态。
        if (codes.isEmpty()) return "Stub: no transaction codes"

        val ok = hookExecutable(onTransact) { chain ->
            val code = chain.args.getOrNull(0) as? Int
            val returnsLong = code?.let { codes[it] }
            if (code == null || returnsLong == null) return@hookExecutable chain.proceed()

            val caller = blockedCallerOrNull()
            if (bump(txnBudget)) {
                ModuleLog.i(
                    tag,
                    "a11y txn code=$code caller=${CallerGuard.lastCaller ?: "?"} blocked=${caller != null}",
                )
            }
            if (caller == null) return@hookExecutable chain.proceed()

            val reply = chain.args.getOrNull(2) as? Parcel
            if (reply == null) return@hookExecutable chain.proceed()

            // 不调用 AMS，直接写一份"什么都没有"的应答。
            // AIDL 应答格式：writeNoException() 先写一个 int 0，然后才是结果本身。
            reply.setDataPosition(0)
            reply.writeInt(0)
            if (returnsLong) reply.writeLong(0L) else reply.writeInt(0)

            ModuleLog.i(tag, "masked for $caller: a11y txn $code -> ${if (returnsLong) "0L" else "[]"}")
            Diagnostics.reportFirstHit(caller, "a11y.onTransact($code)")
            true
        }
        return if (ok) "Stub#onTransact ok(${codes.size})" else "Stub#onTransact FAILED"
    }

    /**
     * 读出 AIDL 的 `TRANSACTION_*` 常量（名字去掉前缀 → 事务号）。
     *
     * 为什么不能只 `getDeclaredField("TRANSACTION_addClient")`：不同 AIDL 版本把它放在
     * 接口还是 `$Stub` 里并不一致，而且有些 ROM 会把它挪到父类/接口上。这里把整条继承链
     * 的静态 int 字段全扫一遍，再用 `getTransactionName(int)` 兜底——后者是 stable AIDL
     * 生成的公开静态方法，即使字段一个都反射不到也能反查出名字到号的映射。
     */
    private fun transactionCodes(stub: Class<*>): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (c in generateSequence(stub) { it.superclass } + stub.interfaces.asList()) {
            val fields = runCatching { c.declaredFields }.getOrNull().orEmpty()
            for (f in fields) {
                if (!f.name.startsWith("TRANSACTION_")) continue
                if (f.type != Int::class.javaPrimitiveType) continue
                val v = runCatching { f.isAccessible = true; f.getInt(null) }.getOrNull() ?: continue
                out.putIfAbsent(f.name.removePrefix("TRANSACTION_"), v)
            }
        }
        // 字段和 getTransactionName 两条路都要试，不能"字段一个都没扫到才兜底"：
        // 实测这几个字段是 package-private（access=0x0018，没有 PUBLIC），
        // 反射能否读取取决于设备上的 hidden API 策略，可能只失败一部分。
        val missing = listOf("addClient", "getEnabledAccessibilityServiceList").any { out[it] == null }
        if (missing) {
            val nameOf = runCatching {
                stub.getMethod("getTransactionName", Int::class.javaPrimitiveType)
            }.getOrNull()
            if (nameOf != null) {
                for (code in 0..100) {
                    val name = runCatching { nameOf.invoke(null, code) as? String }.getOrNull() ?: continue
                    out.putIfAbsent(name, code)
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------ Settings.Secure 读取路径

    private fun hookContentProviderTransport(): String {
        val clazz = findClass("android.content.ContentProvider\$Transport")
        if (clazz == null) {
            ModuleLog.e(tag, "ContentProvider\$Transport not found; Settings.Secure hook NOT installed")
            return "Transport: class not found"
        }
        val candidates = clazz.declaredMethods.filter { it.name == "call" && it.returnType == Bundle::class.java }
        if (candidates.isEmpty()) {
            ModuleLog.e(tag, "ContentProvider\$Transport#call not found")
            return "Transport: no call()"
        }
        ModuleLog.i(tag, "Transport#call candidates: " + candidates.joinToString { signatureOf(it) })
        val hooked = mutableListOf<String>()
        candidates.forEach { method ->
            if (method.parameterTypes.none { it == String::class.java }) return@forEach
            if (hookExecutable(method) { chain -> onSettingsCall(chain) }) hooked += signatureOf(method)
        }
        return if (hooked.isEmpty()) "Transport: hook failed" else "Transport: " + hooked.joinToString(",")
    }

    /**
     * `Transport#call` 的 after 逻辑。
     *
     * 参数形状有两种（Android 10 起多了 AttributionSource）：
     *   call(AttributionSource, String authority, String method, String arg, Bundle extras)  -> 6 参含 this
     *   call(String authority, String method, String arg, Bundle extras)                      -> 5 参含 this
     * 不靠位置硬猜，直接从 `chain.args` 里按类型取第一个 String 当 authority、第二个当 method、
     * 第三个当 arg。
     *
     * 自检探针（[Const.PROBE_KEY]）在**调用原实现之前**就返回：那个 key 在系统设置里并不存在，
     * 让 SettingsProvider 去查一个不存在的键，行为随 ROM 而异（可能直接抛异常），没必要冒这个险。
     */
    private fun onSettingsCall(chain: XposedInterface.Chain): Any? {
        runCatching { ensureAmsHooksFromRuntime() }

        val strings = chain.args.filterIsInstance<String>()
        if (bump(transportBudget)) {
            ModuleLog.i(tag, "Transport#call entered: strings=$strings")
        }
        if (strings.size >= 3 && strings[0] == SETTINGS_AUTHORITY && strings[1] == CALL_METHOD_GET_SECURE) {
            val key = strings[2]
            if (key == Const.PROBE_KEY && isModuleCaller()) {
                // 顺手按最新内容重读一次配置：框架的变更通知不保证送到被注入的进程，
                // 模块 App 每次问探针就是一次"请按现在的配置重新判定"的机会。
                runCatching { ConfigStore.forceReload() }
                return probeBundle()
            }
        }

        val result = chain.proceed()
        if (strings.size < 3) return result
        val authority = strings[0]
        val method = strings[1]
        val key = strings[2]
        if (authority != SETTINGS_AUTHORITY || method != CALL_METHOD_GET_SECURE) return result

        val bundle = result as? Bundle ?: return result
        val replacement = replacementFor(key) ?: return result

        val caller = blockedCallerOrNull()
        if (probeBudget.getAndUpdate { if (it > 0) it - 1 else it } > 0) {
            ModuleLog.i(tag, "GET_secure key=$key caller=${CallerGuard.lastCaller ?: "?"} blocked=${caller != null}")
        }
        if (caller == null) return result

        patch(bundle, replacement)
        Diagnostics.reportFirstHit(caller, "GET_secure($key)")
        return bundle
    }

    /**
     * `SettingsProvider#call(String method, String arg, Bundle extras)` 的拦截逻辑。
     *
     * 与 [onSettingsCall] 是同一件事的两个层次：Transport 是 binder 外壳（可能被内联），
     * 这里是 provider 的实现本体（一定会被调用）。两层都挂着也不会重复生效——
     * 谁先命中就把 value 改掉，另一层看到的已经是改好的值，写入是幂等的。
     */
    private fun onProviderCall(chain: XposedInterface.Chain): Any? {
        // 这里是全模块最靠得住的"系统已经跑起来了"的信号（provider 每秒都在被调用），
        // 顺手在这里补挂 AMS 那侧——开机早期拿不到真正的 AMS 类，只能等到现在。
        runCatching { ensureAmsHooksFromRuntime() }

        val args = chain.args
        val method = args.getOrNull(0) as? String
        val arg = args.getOrNull(1) as? String
        if (bump(providerBudget)) {
            ModuleLog.i(tag, "SettingsProvider#call entered: method=$method arg=$arg")
        }

        if (method == CALL_METHOD_GET_SECURE && arg == Const.PROBE_KEY && isModuleCaller()) {
            runCatching { ConfigStore.forceReload() }
            return probeBundle()
        }

        val result = chain.proceed()
        if (method != CALL_METHOD_GET_SECURE) return result
        val key = arg ?: return result
        val replacement = replacementFor(key) ?: return result
        val caller = blockedCallerOrNull() ?: return result
        val bundle = result as? Bundle ?: return result
        patch(bundle, replacement)
        ModuleLog.i(tag, "masked for $caller: $key -> \"$replacement\"")
        Diagnostics.reportFirstHit(caller, "GET_secure($key)")
        return bundle
    }

    /** 需要伪造的键与伪造值；其余键一律放行 */
    private fun replacementFor(key: String): String? = when (key) {
        ENABLED_ACCESSIBILITY_SERVICES -> ""
        ACCESSIBILITY_ENABLED -> "0"
        else -> null
    }

    /**
     * 改写 provider 返回的 Bundle。
     *
     * 既要改 value，也要让 libcore 的 generation index 失效，否则
     * `Settings.Secure` 侧可能仍用自己缓存里的旧值。
     */
    private fun patch(bundle: Bundle, replacement: String) {
        (bundle as BaseBundle).putString(VALUE_KEY, replacement)
        bundle.putInt(GENERATION_INDEX_KEY, -1)
    }

    // ------------------------------------------------------------ 诊断探针

    /**
     * 确定性探针：hook `AccessibilityManagerService#dump`。
     *
     * `dump` 只在 `dumpsys accessibility` 时被调用，是冷方法、不可能被内联，
     * 因此它能不能触发，正好把两件事分开：
     *
     *  - 触发 → hook 机制在这个 system_server 里是活的，addClient 那侧不触发就只能是
     *    "被内联"或"没有调用方"；
     *  - 不触发 → 连冷方法都挂不上，说明问题在 hook 机制/安装时机，不在具体目标方法。
     *
     * 除了打一条日志不改任何行为。
     */
    private fun hookDumpProbe(): String {
        val clazz = findAmsClass()
        if (clazz == null) {
            ModuleLog.e(tag, "AccessibilityManagerService not found; dump probe NOT installed")
            return "no class"
        }
        val match = clazz.declaredMethods.firstOrNull {
            it.name == "dump" && it.parameterCount == 3 && it.returnType == Void.TYPE
        }
        if (match == null) {
            ModuleLog.e(
                tag,
                "AMS#dump not found; candidates: " +
                    clazz.declaredMethods.filter { it.name == "dump" }.joinToString { signatureOf(it) },
            )
            return "MISSING"
        }
        val ok = hookExecutable(match) { chain ->
            ModuleLog.i(tag, "PROBE dump entered: hook body runs inside system_server")
            chain.proceed()
        }
        return if (ok) "ok" else "FAILED"
    }

    /**
     * 把可能内联了目标方法的调用方整类反优化。
     *
     * 只列已知会调用被 hook 方法的那几个 binder 入口类，代价可控（每次开机一次），
     * 又足以让"已经被 AOT 编译并内联"的旧调用点失效。
     */
    private fun deoptimizeCallers() {
        CALLER_CLASSES.forEach { name ->
            val clazz = findClass(name) ?: return@forEach
            val methods = clazz.declaredMethods
            var ok = 0
            methods.forEach { m ->
                if (runCatching { module.deoptimize(m) }.getOrDefault(false)) ok++
            }
            ModuleLog.i(tag, "deoptimized $name: $ok/${methods.size} method(s)")
        }
    }

    // ------------------------------------------------------------ 自检探针

    /**
     * 只有模块自己能拿到探针的回答。
     *
     * 回答里包含"哪些包正在被隐藏"，那是模块的使用者自己的配置；任何第三方应用问一次就能
     * 反推出模块是否存在、以及谁的隐藏状态被处理过。所以先确认调用方包名，不是模块就直接放行
     * （让 SettingsProvider 按它自己的规则处理这个不存在的键）。
     */
    private fun isModuleCaller(): Boolean =
        runCatching { PackageNames.callerPackages().any { it == Const.MODULE_PACKAGE } }.getOrDefault(false)

    /**
     * system_server 侧的自检回答：hook 装上了什么、当前生效的隐藏列表是什么、
     * UID→包名解析走到了哪条路。
     *
     * 这些读数以前只有 root 才能从 logcat 里看到，而"界面显示的勾选"与"system_server 真正
     * 执行的列表"是两回事——探针就是把后者交回给模块界面。
     */
    private fun probeBundle(): Bundle = Bundle().apply {
        val caller = runCatching { PackageNames.callerPackageName() }.getOrNull() ?: "-"
        val blocked = runCatching { ConfigStore.blockedSnapshot().sorted() }.getOrDefault(emptyList())
        putString(
            VALUE_KEY,
            buildString {
                append("hook=").append(installedNote).append('\n')
                append("pid=").append(android.os.Process.myPid()).append('\n')
                append("caller=").append(caller).append('\n')
                append("blocked=").append(blocked.joinToString(",")).append('\n')
                append("blockedSelf=").append(if (blocked.contains(Const.MODULE_PACKAGE)) "1" else "0").append('\n')
                append("queries=").append(CallerGuard.queries.get()).append('\n')
                append("hits=").append(CallerGuard.hits.get()).append('\n')
                append("resolver=").append(PackageNames.resolutionPath)
            },
        )
        putInt(GENERATION_INDEX_KEY, -1)
    }

    // ------------------------------------------------------------ 工具

    /** 调用方在被隐藏列表里时返回它的包名，否则返回 null（含解析失败 → 不拦截） */
    private fun blockedCallerOrNull(): String? = CallerGuard.blockedCallerOrNull()

    private fun findClass(name: String): Class<*>? = runCatching { Class.forName(name, false, classLoader) }
        .onFailure { ModuleLog.w(tag, "Class.forName($name) failed: ${it.message}") }
        .getOrNull()

    private inline fun hookMethod(
        clazz: Class<*>,
        name: String,
        paramCount: Int,
        accept: (Array<Class<*>>) -> Boolean,
        crossinline body: (XposedInterface.Chain) -> Any?,
    ): String {
        val match = clazz.declaredMethods.firstOrNull { it.name == name && it.parameterCount == paramCount && accept(it.parameterTypes) }
        if (match == null) {
            ModuleLog.e(tag, "$name/$paramCount not found in ${clazz.name}; candidates: " +
                clazz.declaredMethods.filter { it.name == name }.joinToString { signatureOf(it) })
            return "$name:MISSING"
        }
        return if (hookExecutable(match) { body(it) }) "$name:ok" else "$name:FAILED"
    }

    private fun hookExecutable(
        executable: Executable,
        logBodyFailure: Boolean = true,
        body: (XposedInterface.Chain) -> Any?,
    ): Boolean {
        try {
            // 先反优化，再挂钩子。
            //
            // ART 会把 system_server 里的热点方法提前编译，并**把方法体内联进调用点**。
            // 一旦被内联，调用方执行的是复制出去的那份代码，永远不会经过方法本身——
            // 挂在方法上的 hook 于是"注册成功、日志正常、就是不触发"。
            // `deoptimize` 把这段已编译代码退回解释执行，钩子才重新可见。
            //
            // 这个项目恰恰全是 system_server 里的热点方法（addClient、Transport#call 都是
            // 每次调用都要走的高频入口），所以这一步不是优化，是生效前提。
            val deoptimized = runCatching { module.deoptimize(executable) }
                .onFailure { ModuleLog.w(tag, "deoptimize ${signatureOf(executable)} failed: ${it.message}") }
                .getOrDefault(false)

            module.hook(executable)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    try {
                        body(chain)
                    } catch (t: Throwable) {
                        // 记录后原样抛出，**不能**再调一次 chain.proceed()：
                        //   - libxposed 的 PROTECTIVE 语义是"hooker 自身异常由框架吞掉并按没有 hook 继续"，
                        //     不需要这里手动 proceed；
                        //   - 而 proceed() 抛出的异常按文档必须原样传播给调用方。
                        // 以前 catch 后又 proceed 一次，等于让原方法执行两遍：SettingsProvider 的
                        // 写设置调用会因此重复抛 SecurityException，副作用也会发生两次。
                        if (logBodyFailure) {
                            ModuleLog.e(tag, "hook body failed for ${signatureOf(executable)}", t)
                        }
                        throw t
                    }
                }
            ModuleLog.i(tag, "hooked ${signatureOf(executable)} (deoptimized=$deoptimized)")
            return true
        } catch (t: Throwable) {
            ModuleLog.e(tag, "hook ${signatureOf(executable)} failed", t)
            return false
        }
    }

    private fun signatureOf(executable: Executable): String =
        executable.name + "(" + executable.parameterTypes.joinToString(",") { it.simpleName } + ")"

    private fun isInt(type: Class<*>): Boolean = type == Int::class.javaPrimitiveType || type == Integer::class.java

    /** 预算式心跳：前 N 次返回 true，之后恒 false（不引入原子写以外的开销） */
    private fun bump(counter: AtomicInteger): Boolean =
        counter.getAndUpdate { if (it > 0) it - 1 else it } > 0

    private companion object {
        const val AMS_CLASS = "com.android.server.accessibility.AccessibilityManagerService"
        const val A11Y_STUB_CLASS = "android.view.accessibility.IAccessibilityManager\$Stub"
        const val SETTINGS_PROVIDER_CLASS = "com.android.providers.settings.SettingsProvider"

        /**
         * 会调用被 hook 方法、且本身是 AOT 热点的 binder 入口。
         *
         * - `ContentProviderNative`：`onTransact` → `Transport#call`
         * - `ContentProvider$Transport`：自身的其它方法也可能内联了 `call`
         * - `IAccessibilityManager$Stub`：`onTransact` → `addClient` / `getEnabledAccessibilityServiceList`
         */
        val CALLER_CLASSES = arrayOf(
            "android.content.ContentProviderNative",
            "android.content.ContentProvider\$Transport",
            "android.view.accessibility.IAccessibilityManager\$Stub",
        )

        const val SETTINGS_AUTHORITY = "settings"
        const val CALL_METHOD_GET_SECURE = "GET_secure"
        const val ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
        const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
        const val VALUE_KEY = "value"
        const val GENERATION_INDEX_KEY = "_generation_index"
    }
}
