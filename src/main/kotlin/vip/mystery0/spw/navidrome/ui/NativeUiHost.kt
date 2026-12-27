@file:OptIn(
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
    androidx.compose.runtime.InternalComposeApi::class,
)

package vip.mystery0.spw.navidrome.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import vip.mystery0.spw.navidrome.AppSession
import vip.mystery0.spw.navidrome.NavidromePlugin
import vip.mystery0.spw.navidrome.credentials.CredentialStore
import vip.mystery0.spw.navidrome.host.NavidromePlaybackExtension
import vip.mystery0.spw.navidrome.host.NativePlaylistImporter
import vip.mystery0.spw.navidrome.host.StubCoverHook

/** 仅追加本插件页面；在共享配置页之后绘制，避免争用替换槽位。 */
object NativeUiHost {
    private var handle: HookHandle? = null
    private var state: NativeState? = null
    private var sidebar: NativeSidebar? = null
    private var stubCoverHook: StubCoverHook? = null
    private var configBinding: HostUiResolver.ConfigPage? = null
    var sidebarUnavailable by mutableStateOf(false)
        private set

    var stubCoverHookUnavailable by mutableStateOf(false)
        private set

    @JvmStatic
    fun install(version: String, session: AppSession, store: CredentialStore) {
        HostTheme.validate()
        val loader = NativeUiHost::class.java.classLoader
        val reflection = HostUiResolver.reflection(loader)
        val binding = HostUiResolver.configPage(reflection)
        configBinding = binding
        try {
            val target = binding.target
            handle =
                WorkshopApi.hookRegistrar.afterComposable(
                    target.declaringClass.name,
                    target.name,
                    binding.caller.name,
                    target.parameterTypes.takeWhile { it != Composer::class.java }.map { it.name },
                    100,
                    Panel,
                )
            // 配置页注册成功后再恢复凭据；侧栏失败不撤销配置页。
            val importer = NativePlaylistImporter(version, reflection)
            state = NativeState(session, store, importer::create)
        } catch (t: Throwable) {
            uninstall()
            throw t
        }
        sidebarUnavailable = false
        try {
            sidebar =
                NativeSidebar(HostUiResolver.sidebar(reflection, NavidromePlugin.ID)) {
                        sidebarUnavailable = true
                    }
                    .also { it.install() }
        } catch (t: Throwable) {
            sidebar?.close()
            sidebar = null
            sidebarUnavailable = true
            System.err.println(
                "[SPW Navidrome] Sidebar hook unavailable: " + t.javaClass.simpleName,
            )
        }
        // 歌词使用独立扩展点，封面钩子不可用时也应继续工作。
        NavidromePlaybackExtension.bind(session.stubResolver())
        stubCoverHookUnavailable = false
        try {
            stubCoverHook =
                StubCoverHook(StubCoverHook.resolve(reflection), session.stubResolver()).also {
                    it.install()
                }
        } catch (t: Throwable) {
            stubCoverHook?.close()
            stubCoverHook = null
            stubCoverHookUnavailable = true
            System.err.println(
                "[SPW Navidrome] Stub cover hook unavailable: " + t.javaClass.simpleName,
            )
        }
        System.out.println("[SPW Navidrome] Native UI resolved for host " + version)
    }

    @JvmStatic
    fun uninstall() {
        try {
            NavidromePlaybackExtension.bind(null)
            stubCoverHook?.close()
        } finally {
            stubCoverHook = null
            try {
                sidebar?.close()
            } finally {
                sidebar = null
                try {
                    handle?.unhook()
                } finally {
                    handle = null
                    configBinding = null
                    state?.close()
                    state = null
                }
            }
        }
    }

    private object Panel : ComposableHook() {
        @Composable
        override fun Content(call: UiHookCall) {
            val args = call.arguments
            val route = args.getOrNull(0)
            val binding = configBinding
            val id =
                try {
                    if (route != null && binding?.route?.isInstance(route) == true)
                        binding.pluginId.invoke(route)
                    else null
                } catch (t: Exception) {
                    null
                }
            val current = state
            if (id == NavidromePlugin.ID && current != null) {
                val palette = HostTheme.read()
                if (palette != null)
                    CompositionLocalProvider(LocalNativePalette provides palette) { Page(current) }
                else
                    Box(Modifier.fillMaxSize().background(Color(0xff20242c)).padding(24.dp)) {
                        BasicText(
                            "当前宿主主题不可用，无法显示 Navidrome 页面。请重启插件或检查宿主兼容性。",
                            style = TextStyle(color = Color.White, fontSize = 16.sp),
                        )
                    }
            }
        }
    }
}

/** 同一个配置入口承载互斥的连接态和音乐库页面。 */
@Composable
private fun Page(s: NativeState) {
    DisposableEffect(s) {
        s.attachPage()
        onDispose { s.detachPage() }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(palette.background)) {
        val wide = maxWidth >= 780.dp
        when {
            s.restoring -> RestoringScreen()
            !s.connected -> LoginScreen(s)
            else -> LibraryScreen(s, wide)
        }
    }
}
