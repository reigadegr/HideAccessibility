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
 * 生效的拦截点只有两个——都是"应用自己去问系统：我这儿开了无障碍吗？"的入口：
 *
 *  1. `IAccessibilityManager$Stub#onTransact`（事务层，所有无障碍 binder 调用的必经入口）：
 *     应用进程第一次用 `AccessibilityManager` 时会经 `addClient` 注册 client，拿到的 long 是
 *     "你该看到的状态位掩码"——应答 0L 等于告诉它无障碍没开、也没有服务在跑，而且注册不上
 *     client 也就收不到后续把真实状态推回来的 setState；`getEnabledAccessibilityServiceList`
 *     则应答空列表。不挂 `AccessibilityManagerService#addClient` 那样的方法级 hook：
 *     实测被 AOT 内联进 onTransact 永不触发，为了让它可触发要把 AMS 整类反优化
 *     （见 [hookAccessibilityTransactions]）。
 *  2. `SettingsProvider#call("GET_secure", key, ...)`（设置读取层）：应用通过
 *     `Settings.Secure.getString(ENABLED_ACCESSIBILITY_SERVICES/ACCESSIBILITY_ENABLED)`
 *     读设置时，把返回值改掉（只对这两个 key、只对被隐藏的调用方）。
 *
 * 另有一个只打日志的诊断探针：`AccessibilityManagerService#dump`（见 [hookDumpProbe]）。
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

    /**
     * hook 体是否真的被调用过的心跳计数。
     *
     * "装上了"和"被执行了"是两件事：`module.hook()` 返回成功只说明框架接受了这次注册，
     * 目标方法有没有走到我们的代码里，只能看它有没有被执行。日志里只出现 `hooked ...`
     * 而没有任何命中记录时，这两种情况看起来完全一样。
     *
     * 因此每个 hook 体入口都记一条（各限前几条），把"没装"和"装了但没被调用"分开。
     */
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
        val probe = hookDumpProbe()

        val note = "accessibility=$a11y\ntxn=$txn\ndump=$probe"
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
        val note = tryInstallSettingsProvider(classLoader)
        // 这一层是开机后在 onPackageLoaded 里补挂的，install() 的安装结果里还没有它。
        // 也记进 installedNote：探针会把它回传给模块界面，root 都不用开 logcat。
        installedNote = "$installedNote;settings=$note"
        return note
    }

    private fun tryInstallSettingsProvider(classLoader: ClassLoader): String {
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
            ModuleLog.w(tag, "AccessibilityManagerService not reachable; relying on Stub#onTransact only")
            return "AMS: class not found"
        }
        return installAccessibilityHooks(clazz)
    }

    /**
     * AMS 侧只做**可达性诊断**，不再挂方法级 hook。
     *
     * 这里曾经挂着 `addClient` / `getEnabledAccessibilityServiceList` 两个方法级 hook，
     * 实测命中数恒为 0：它们被 AOT 内联进 `IAccessibilityManager$Stub.onTransact`，
     * 而为了这两个不生效的 hook 要把 AMS 整类反优化，代价是每次无障碍调用都退回解释执行。
     * 真正生效的是事务层（见 [hookAccessibilityTransactions]），这里只留一条日志，
     * 方便判断"AMS 类能不能拿到"。
     */
    private fun installAccessibilityHooks(clazz: Class<*>): String {
        if (!hookedAmsClasses.add(clazz)) return "already checked"
        return "AMS reachable: ${clazz.name}"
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
        ModuleLog.i(tag, "a11y transaction codes: " + all.entries.joinToString { "${it.value}->${it.key}" })

        // 目标事务号，-1 = 没读到（AIDL 事务号恒为正，-1 不可能与真实值撞上）。
        // 存两个 Int 而不是 Map<Int, Boolean>：hook 体先进于**每次**无障碍 binder 调用
        // （事件上报也走同一个 onTransact），两次 int 比对比装箱后查表便宜。
        fun codeOf(name: String): Int {
            val code = all[name]
            if (code == null) ModuleLog.w(tag, "no TRANSACTION_$name in $A11Y_STUB_CLASS")
            return code ?: -1
        }
        val addClientCode = codeOf("addClient")
        val enabledListCode = codeOf("getEnabledAccessibilityServiceList")
        // `getInstalledAccessibilityServiceList` 不在这里截断：它返回的是 ParceledListSlice，
        // 写个 0 等于给调用方一个 null，应用侧 `slice.getList()` 会直接 NPE。
        // 而且"已安装"与"已启用"是两回事——实测把 Scene 的服务停用（包仍装着）后
        // Luna 就判定为可信环境，说明它看的是启用态，不是安装态。
        val activeCodes = listOf(addClientCode, enabledListCode).count { it >= 0 }
        if (activeCodes == 0) return "Stub: no transaction codes"

        val ok = hookExecutable(onTransact) { chain ->
            // 每次无障碍 binder 事务都会先进这里；绝大多数（事件上报等）不是目标，
            // 放行路径的全部开销就是：一次数组下标 + 两次 int 比较。
            val code = chain.getArg(0) as? Int ?: return@hookExecutable chain.proceed()
            val returnsLong = when (code) {
                addClientCode -> true
                enabledListCode -> false
                else -> return@hookExecutable chain.proceed()
            }

            val caller = blockedCallerOrNull()
            if (bump(txnBudget)) {
                ModuleLog.i(
                    tag,
                    "a11y txn code=$code caller=${CallerGuard.lastCaller ?: "?"} blocked=${caller != null}",
                )
            }
            if (caller == null) return@hookExecutable chain.proceed()

            val reply = chain.getArg(2) as? Parcel ?: return@hookExecutable chain.proceed()

            // 不调用 AMS，直接写一份"什么都没有"的应答。
            // AIDL 应答格式：writeNoException() 先写一个 int 0，然后才是结果本身。
            reply.setDataPosition(0)
            reply.writeInt(0)
            if (returnsLong) reply.writeLong(0L) else reply.writeInt(0)

            logMask("txn:$caller:$code") {
                "masked for $caller: a11y txn $code -> ${if (returnsLong) "0L" else "[]"}"
            }
            Diagnostics.reportFirstHit(caller, "a11y.onTransact($code)")
            true
        }
        return if (ok) "Stub#onTransact ok($activeCodes)" else "Stub#onTransact FAILED"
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

    /**
     * `SettingsProvider#call(String method, String arg, Bundle extras)` 的拦截逻辑。
     *
     * 这是设置读取**唯一**的拦截点。曾经还挂过 `ContentProvider$Transport#call` 做上层
     * 兜底，后来去掉了：那个方法是 `ContentProviderNative.onTransact` 的内联目标，实测
     * 命中数恒为 0，而为了它把 `Transport` 整类 29 个方法反优化，等于让全设备的每次
     * ContentProvider 访问都退回解释执行。留着一个不生效的 hook 还付性能代价，没有意义。
     */
    private fun onProviderCall(chain: XposedInterface.Chain): Any? {
        // 这里是全模块最靠得住的"系统已经跑起来了"的信号（provider 每秒都在被调用），
        // 顺手在这里补挂 AMS 那侧——开机早期拿不到真正的 AMS 类，只能等到现在。
        runCatching { ensureAmsHooksFromRuntime() }

        // getArg 而不是 args：不用先把参数数组物化成 List（这个 hook 每秒被全系统调用）
        val method = chain.getArg(0) as? String
        val arg = chain.getArg(1) as? String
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
        logMask("settings:$caller:$key") { "masked for $caller: $key -> \"$replacement\"" }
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
            // 这个项目挂的恰恰是 system_server 里的热点方法（Stub#onTransact、
            // SettingsProvider#call 都是每次调用都要走的高频入口），所以这一步不是优化，是生效前提。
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

    /**
     * 预算式心跳：前 N 次返回 true，之后恒 false。
     *
     * 预算耗尽后先做一次 volatile 读就返回——`getAndUpdate` 是 CAS 循环外加一次 lambda，
     * 而这个调用挂在每次 hook 都会走到的路径上（`providerBudget` 所在的
     * `SettingsProvider#call` 每秒被全系统调几十上百次），不该为注定不递减的原子减付钱。
     */
    private fun bump(counter: AtomicInteger): Boolean {
        if (counter.get() == 0) return false
        return counter.getAndUpdate { if (it > 0) it - 1 else it } > 0
    }

    /**
     * 命中日志的节流器。
     *
     * 被隐藏的应用很可能会高频轮询（有的检测器每次界面刷新都问一遍无障碍状态），
     * 每命中去写一条日志既拖慢那次调用、也会把真正有用的行冲掉。同一个
     * "调用方 + 目标" 组合每 [MASK_LOG_INTERVAL_MS] 最多一条。
     */
    private val lastMaskLogAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun logMask(key: String, message: () -> String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastMaskLogAt[key]
        if (prev != null && now - prev < MASK_LOG_INTERVAL_MS) return
        lastMaskLogAt[key] = now
        ModuleLog.i(tag, message())
    }

    private companion object {
        const val AMS_CLASS = "com.android.server.accessibility.AccessibilityManagerService"
        const val A11Y_STUB_CLASS = "android.view.accessibility.IAccessibilityManager\$Stub"
        const val SETTINGS_PROVIDER_CLASS = "com.android.providers.settings.SettingsProvider"

        const val CALL_METHOD_GET_SECURE = "GET_secure"
        const val ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
        const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
        const val VALUE_KEY = "value"
        const val GENERATION_INDEX_KEY = "_generation_index"

        /** 同一"调用方 + 目标"组合的命中日志最小间隔 */
        const val MASK_LOG_INTERVAL_MS = 5_000L
    }
}
