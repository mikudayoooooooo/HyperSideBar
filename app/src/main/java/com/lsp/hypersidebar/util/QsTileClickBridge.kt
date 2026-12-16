package com.lsp.hypersidebar.util

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lsp.hypersidebar.prefs.HostPackages
import com.lsp.hypersidebar.prefs.PrefKeys
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.lsp.hypersidebar.util.HLog

/**
 * QS 磁贴 SystemUI 直点桥的发送端（批次 3，配对 hook/SystemUiHook）。
 *
 * 有序广播进 SystemUI 进程，hook 接收器从数据层直点磁贴并回 resultCode：
 * 1=已点击；0=hook 不在（未加作用域/ROM 漂移）/磁贴不在当前 QS/异常。
 * 发送端据结果决定是否走 root 三连兜底（expand-settings，QS 闪现）。
 */
object QsTileClickBridge {

    private const val TAG = "QsTileClick"
    private const val RESULT_TIMEOUT_MS = 2000L

    /**
     * 发送点击指令并阻塞等待 SystemUI 侧应答（快路径 ~10ms；hook 不在时立即返回 false）。
     * 须在后台线程调用。token = 调用方进程各自读取的 remotePrefs 令牌
     * （:ui=RelayToken.read(remotePrefs)，模块=RelayToken.current()）。
     */
    fun sendBlocking(context: Context, componentName: String, token: String?): Boolean =
        send(context, componentName, token, prebind = false)

    /**
     * 预热模式（2026-09-07 fan 呼出预热制）：SystemUI 侧只 prime（绑定+listening+豁免）
     * 不投递点击——fan 呼出时由 FanPrewarmer 调用，用户点击时 TileService 已连接直连。
     */
    fun sendPrebindBlocking(context: Context, componentName: String, token: String?): Boolean =
        send(context, componentName, token, prebind = true)

    /**
     * 查询当前下拉菜单栏的磁贴清单（spec+label，面板顺序；2026-12-15）。
     *
     * 有序广播进 SystemUI 进程，hook 侧回带 resultExtras JSON（见 [QsTileSpecs]）。
     * hook 不在 / 令牌被拒 / 解析失败返回 null；成功但面板为空返回空表。
     * 须在后台线程调用（阻塞等回执 ≤ [RESULT_TIMEOUT_MS]）。
     */
    fun queryPanelTiles(context: Context, token: String?): List<QsPanelTile>? {
        val latch = CountDownLatch(1)
        var json: String? = null
        val intent = Intent(PrefKeys.QS_TILE_LIST_ACTION)
            .setPackage(HostPackages.SYSTEM_UI)
        RelayToken.attach(intent, token)
        return try {
            context.sendOrderedBroadcast(
                intent,
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        if (resultCode == PrefKeys.QS_TILE_LIST_CODE_OK) {
                            json = getResultExtras(false)?.getString(PrefKeys.QS_TILE_LIST_EXTRA)
                        }
                        latch.countDown()
                    }
                },
                Handler(Looper.getMainLooper()),
                0, null, null
            )
            if (!latch.await(RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.i(TAG, "panel tile list timeout")
            }
            json?.let { QsTileSpecs.parsePanelJson(it) }
        } catch (e: Exception) {
            Log.w(TAG, "panel tile list query failed: ${e.message}")
            null
        }
    }

    private fun send(context: Context, componentName: String, token: String?, prebind: Boolean): Boolean {
        val latch = CountDownLatch(1)
        var delivered = false
        // 显式定向 SystemUI 主进程（SystemUiHook 接收器所在）：本广播携带令牌，
        // 隐式发送任意 App 的动态接收器都能截收（0912 审查，与 sendSync 同类修复）
        val intent = Intent(PrefKeys.QS_TILE_CLICK_ACTION)
            .setPackage(HostPackages.SYSTEM_UI)
            .putExtra(PrefKeys.QS_TILE_CLICK_EXTRA, componentName)
            .putExtra(PrefKeys.QS_TILE_PREBIND_EXTRA, prebind)
        RelayToken.attach(intent, token)
        try {
            context.sendOrderedBroadcast(
                intent,
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        delivered = resultCode == SystemUiHookResult.RESULT_CLICKED
                        latch.countDown()
                    }
                },
                Handler(Looper.getMainLooper()),
                Activity.RESULT_OK, null, null
            )
        } catch (e: Exception) {
            HLog.w(TAG, "send failed: ${e.message}")
            return false
        }
        latch.await(RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        HLog.i(TAG, "${if (prebind) "prebind" else "click"} sent: cn=$componentName delivered=$delivered")
        return delivered
    }
}

/** SystemUiHook 的 resultCode 语义（隔离对象避免 util 反向依赖 hook 包）。 */
object SystemUiHookResult {
    const val RESULT_CLICKED = 1
}
