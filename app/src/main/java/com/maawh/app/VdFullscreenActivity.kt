package com.maawh.app

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.maawh.app.databinding.ActivityVdFullBinding

/** 虚拟屏全屏页：横屏，画面按中心缩小到约90%并居中，右上角 × 退出 */
class VdFullscreenActivity : AppCompatActivity() {

    companion object {
        /** 全屏页是否在前台：MainActivity.onStop 据此抑制悬浮窗（全屏时不需要画中画） */
        @Volatile
        var isResumed = false
    }

    private lateinit var binding: ActivityVdFullBinding
    private val handler = Handler(Looper.getMainLooper())
    private var appliedW = 0
    private var appliedH = 0
    private var appliedAspect = 0f

    /** 画面缩放档（右上角 ⤢ 循环切换）：1.0 = 等比铺满全屏，往下是缩小档 */
    private val zoomSteps = floatArrayOf(1f, 0.7f, 0.5f)
    private var zoomStep = 0
    private val zoom: Float get() = zoomSteps[zoomStep]

    /** 键盘输入条是否展开 */
    private var inputBarShown = false

    /** 界面整体缩放（与主界面同一份设置，见 DisplayScale） */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DisplayScale.wrap(newBase))
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
    }

    override fun onPause() {
        super.onPause()
        isResumed = false
    }

    override fun onStop() {
        super.onStop()
        // 从全屏按 HOME 回桌面：主界面不在前台不会弹悬浮窗，这里接手
        //（× 退出走 isFinishing=true 分支——回主界面，由主界面自己接管预览）
        if (!isFinishing) {
            FloatingPanel.showForBackground(this)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            // 帧还没到过（VdShared 空）也照常布局+切换直渲路径，只是没有位图可上
            fitFrame(VdShared.frame)
            handler.postDelayed(this, 200)
        }
    }

    private fun fitFrame(bmp: android.graphics.Bitmap?) {
        binding.root.post {
            val rw = binding.root.width
            val rh = binding.root.height
            if (rw <= 0 || rh <= 0) return@post
            // SurfaceView 常驻可见（可见性死锁坑见 MainActivity.vdUiTick）
            val native = VdPreview.nativeActive
            // 非直渲时 TextureView 置透明（残留最后一帧会挡住降级位图，同 MainActivity）
            val sv = binding.vdSurface
            val wantAlpha = if (native) 1f else 0f
            if (sv.alpha != wantAlpha) sv.alpha = wantAlpha
            val aspect = if (bmp != null && bmp.width > 0) bmp.width.toFloat() / bmp.height.toFloat()
            else MaaConst.VD_W.toFloat() / MaaConst.VD_H.toFloat()
            // 尺寸/比例变化时才重算布局
            if (appliedW != rw || appliedH != rh || kotlin.math.abs(appliedAspect - aspect) > 0.01f) {
                appliedW = rw
                appliedH = rh
                appliedAspect = aspect
                var h = rh * zoom
                var w = h * aspect
                if (w > rw) {
                    w = rw.toFloat()
                    h = w / aspect
                }
                // 直渲 Surface 与位图 ImageView 同一个 90% 居中框，观感一致
                val lp = android.widget.FrameLayout.LayoutParams(w.toInt(), h.toInt(),
                    android.view.Gravity.CENTER)
                binding.vdImg.layoutParams = lp
                binding.vdSurface.layoutParams = android.widget.FrameLayout.LayoutParams(w.toInt(), h.toInt(),
                    android.view.Gravity.CENTER)
            }
            // 新帧每次都更新画面（直渲接管时 vdImg 在底下被盖住，省略位图上传）
            if (bmp != null && !native) binding.vdImg.setImageBitmap(bmp)
            // 帧率角标（VdPreview 每秒刷新，值变化才 setText）
            val ft = VdPreview.fpsText
            if (ft != binding.fpsText.tag) {
                binding.fpsText.tag = ft
                if (ft == null) {
                    binding.fpsText.visibility = android.view.View.GONE
                } else {
                    binding.fpsText.text = ft
                    binding.fpsText.visibility = android.view.View.VISIBLE
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.attributes.layoutInDisplayCutoutMode =
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        binding = ActivityVdFullBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.vdImg).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        binding.vdClose.setOnClickListener { finish() }
        // 【⌨ 键盘】MAA-Meow 式输入条：原生系统键盘输入，ASCII 按键直注入 / 中文剪贴板粘贴链
        binding.vdKb.setOnClickListener { setInputBar(!inputBarShown) }
        // 【✕】收起输入条（顺带收软键盘）
        binding.btnVdClose.setOnClickListener { setInputBar(false) }
        binding.etVdInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendVdInput()
                true
            } else false
        }
        binding.btnVdSend.setOnClickListener { sendVdInput() }
        // 【⌫】删输入框末字符（本地编辑，与软键盘互补）
        binding.btnVdDel.setOnClickListener {
            val t = binding.etVdInput
            val s = t.text?.toString() ?: return@setOnClickListener
            if (s.isNotEmpty()) {
                t.setText(s.dropLast(1))
                t.setSelection(t.text.length)
            }
        }
        // 【↵】向虚拟屏游戏注入 KEYCODE_ENTER（游戏内确认/换行）
        binding.btnVdEnter.setOnClickListener { Thread { ShizukuShell.injectKeyVD(66) }.start() }
        // 【⤢ 缩放档】循环 铺满 → 70% → 50%，fitFrame 按 zoom 重算；toast 报当前档
        binding.vdZoom.setOnClickListener {
            zoomStep = (zoomStep + 1) % zoomSteps.size
            appliedW = 0
            appliedH = 0
            appliedAspect = 0f
            android.widget.Toast.makeText(
                this, "缩放 ${(zoomSteps[zoomStep] * 100).toInt()}%", android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        binding.vdImg.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    fullDownX = ev.x; fullDownY = ev.y
                    fullGestureActive = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val (vw, vh) = vdDims()
                    val dist = kotlin.math.hypot(
                        (ev.x - fullDownX).toDouble(), (ev.y - fullDownY).toDouble())
                    if (!fullGestureActive) {
                        if (dist > 10) {
                            fullGestureActive = true
                            val sx = (fullDownX / v.width * vw).toInt().coerceIn(0, vw - 1)
                            val sy = (fullDownY / v.height * vh).toInt().coerceIn(0, vh - 1)
                            ShizukuShell.touchDown(sx, sy)
                            android.util.Log.i("MaaWH", "全屏手势开始 ($sx,$sy)")
                        }
                    } else {
                        val mx = (ev.x / v.width * vw).toInt().coerceIn(0, vw - 1)
                        val my = (ev.y / v.height * vh).toInt().coerceIn(0, vh - 1)
                        ShizukuShell.touchMove(mx, my)
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val (vw, vh) = vdDims()
                    if (fullGestureActive) {
                        val ex = (ev.x / v.width * vw).toInt().coerceIn(0, vw - 1)
                        val ey = (ev.y / v.height * vh).toInt().coerceIn(0, vh - 1)
                        ShizukuShell.touchUp(ex, ey)
                        fullGestureActive = false
                        android.util.Log.i("MaaWH", "全屏手势结束 ($ex,$ey)")
                    } else {
                        // 点击：只发虚拟屏 tap
                        val nx = (ev.x / v.width * vw).toInt().coerceIn(0, vw - 1)
                        val ny = (ev.y / v.height * vh).toInt().coerceIn(0, vh - 1)
                        Thread {
                            val r = ShizukuShell.injectTapVD(nx, ny)
                            android.util.Log.i("MaaWH", "全屏注入 ($nx,$ny): $r")
                        }.start()
                    }
                }
            }
            true
        }
        handler.post(tick)
    }

    /** 输入条显隐 + 软键盘联动 */
    private fun setInputBar(show: Boolean) {
        inputBarShown = show
        binding.vdInputBar.visibility =
            if (show) android.view.View.VISIBLE else android.view.View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as
            android.view.inputmethod.InputMethodManager
        if (show) {
            binding.etVdInput.requestFocus()
            imm.showSoftInput(binding.etVdInput, 0)
        } else {
            imm.hideSoftInputFromWindow(binding.etVdInput.windowToken, 0)
        }
    }

    /** 输入条发送：ASCII 走服务端按键直注入，中文降级剪贴板粘贴链（写剪贴板 → PASTE → 还原） */
    private fun sendVdInput() {
        val text = binding.etVdInput.text?.toString() ?: return
        if (text.isEmpty()) return
        binding.etVdInput.setText("")
        Thread {
            val ok = runCatching { ShizukuShell.sendTextToGame(text, this) }.getOrDefault(false)
            runOnUiThread {
                if (!ok) {
                    binding.etVdInput.setText(text)
                    android.widget.Toast.makeText(this, "发送失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** 全屏页坐标基准：展示帧为 VD 帧的 1/2（×2 还原 VD 原生坐标） */
    private fun vdDims(): Pair<Int, Int> {
        val bmp = VdShared.frame
        return Pair(
            if (bmp != null) (bmp.width * 2) else MaaConst.VD_W,
            if (bmp != null) (bmp.height * 2) else MaaConst.VD_H
        )
    }

    private var fullDownX = 0f
    private var fullDownY = 0f
    private var fullGestureActive = false

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tick)
    }
}
