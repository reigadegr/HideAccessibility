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

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import app.hide.accessibility.Const
import app.hide.accessibility.data.ConfigStore

/**
 * 模块入口（libxposed API 102）。
 *
 * 入口类名写在 `META-INF/xposed/java_init.list`，框架在**每个被注入的进程**都会 new 一个实例。
 *
 * 本模块只注入系统框架（作用域 = `system` + 模块自身，见 `META-INF/xposed/scope.list`）：
 * 要 hook 的 `IAccessibilityManager$Stub#onTransact` 和 `SettingsProvider#call` 都活在
 * system_server 里；模块自身进作用域是为了进程内自测（见 [selfTest]）。
 *
 * 生命周期用 [onSystemServerStarting] 而不是 [onPackageLoaded]：
 * 前者在 system_server 里 `ActivityThread.systemMain()` **之前**触发，此时 framework 类都能加载，
 * 装 hook 的时机也早于任何应用来问"无障碍开了没"。
 */
class ModuleEntry : XposedModule() {

    /**
     * 保留 system_server 侧那一份 hook 安装器。
     *
     * `SettingsProvider` 不是开机早期就能挂的：它作为 `com.android.providers.settings`
     * 这个"包"被加载时才拿到自己的 classloader，只能在 [onPackageLoaded] 里补挂。
     * 所以这里要把实例存下来，而不是装完就丢。
     */
    @Volatile
    private var hooks: FrameworkHooks? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        // 必须最先登记：下面这条日志就要写进框架日志。框架在每个被注入的进程都会回调，
        // 所以登记一定发生在任何 hook 日志之前。
        ModuleLog.attach(this)
        ModuleLog.i(Const.TAG, "module loaded: process=${param.processName} systemServer=${param.isSystemServer}")
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        ModuleLog.i(Const.TAG, "system_server starting, framework api=${apiVersion}, ${frameworkName} ${frameworkVersion}")

        // 配置通道与 hook 安装各自 try：配置读不到时仍要能报出"模块已加载 + hook 结果"
        var configNote = "ok via getRemotePreferences"
        // 传取用动作而不是现成实例：框架的变更通知若不送达，ConfigStore 还能自己重新取一次
        if (!ConfigStore.listen { getRemotePreferences(Const.CONFIG_PREFS_NAME) }) {
            configNote = "FAILED: remote preferences unavailable"
            ModuleLog.e(Const.TAG, "remote preferences unavailable")
        }

        val installer = FrameworkHooks(this, param.classLoader)
        hooks = installer
        val hookResult = runCatching { installer.install() }
            .onFailure { ModuleLog.e(Const.TAG, "install hooks failed", it) }
            .getOrElse { "install threw: ${it.javaClass.simpleName}: ${it.message}" }

        Diagnostics.reportInstalled(hookResult, configNote)
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        // 模块自己的进程：跑一次 hook 机制自测
        if (param.packageName == Const.MODULE_PACKAGE) {
            selfTest(param.defaultClassLoader)
            return
        }

        // SettingsProvider 在 system_server 里以"包"的形式加载，这时才有它自己的
        // classloader —— 也才是挂 `SettingsProvider#call` 的唯一正确时点。
        if (param.packageName == Const.SETTINGS_PROVIDER_PACKAGE) {
            val installer = hooks
            if (installer == null) {
                ModuleLog.w(Const.TAG, "onPackageLoaded(${param.packageName}) before system_server start; skipped")
                return
            }
            val result = runCatching { installer.installSettingsProvider(param.defaultClassLoader) }
                .onFailure { ModuleLog.e(Const.TAG, "install SettingsProvider hook failed", it) }
                .getOrElse { "threw: ${it.javaClass.simpleName}: ${it.message}" }
            ModuleLog.i(Const.TAG, "onPackageLoaded(${param.packageName}): $result")
            return
        }

        // 作用域只有 system，正常不会走到这里；
        // 万一用户把模块勾到了别的应用上，也不要产生任何副作用。
        ModuleLog.i(Const.TAG, "onPackageLoaded(${param.packageName}) ignored")
    }

    /**
     * 自测：验证 libxposed 的 hook **在本机确实会执行到 hook 体**。
     *
     * "装上了"和"被执行了"是两件事。system_server 侧的 hook 只会在特定调用路径上触发，
     * 一旦日志里只有 `hooked ...` 而没有命中记录，就分不清是"没装对"还是"没走到"。
     * 把模块自己加进作用域，在它自己的进程里 hook 一个一定会被调用的方法（Activity#onCreate），
     * 就能用一次"打开模块界面"换来确定的答案：
     *
     *  - 有 `SELFTEST ... fired` → hook 机制本身没问题，问题只出在 system_server 那侧；
     *  - 只有 `SELFTEST ... installed` 而没有 fired → 连应用进程都不执行，说明是框架/API 层面的问题。
     *
     * 自测只打日志，不改任何行为。
     */
    private fun selfTest(classLoader: ClassLoader) {
        runCatching {
            val method = Class.forName("android.app.Activity", false, classLoader)
                .getDeclaredMethod("onCreate", android.os.Bundle::class.java)
            hook(method).intercept { chain ->
                ModuleLog.i(Const.TAG, "SELFTEST activity#onCreate fired: hooks execute in this process")
                chain.proceed()
            }
            ModuleLog.i(Const.TAG, "SELFTEST hook installed in ${android.os.Process.myPid()}")
        }.onFailure { ModuleLog.e(Const.TAG, "SELFTEST hook failed", it) }
    }

    /**
     * 热重载：拒绝"原地重载"，让框架按"需要重启进程"处理。
     *
     * 本模块的状态全在 system_server 里（已注册的 hook、UID→包名缓存、remote prefs 的监听器），
     * 原地重载既无法可靠地撤掉旧 hook，又可能留下旧监听器。返回 false 更安全。
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean = false

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        ModuleLog.i(Const.TAG, "hot reloaded (api=${apiVersion}, priority=${XposedInterface.PRIORITY_HIGHEST})")
    }
}
