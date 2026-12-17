package com.hmlai.agent

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Floating "Dynamic Island"-style partner capsule + on-screen confirmation card.
 * Stays visible over any third-party app while the agent works, offers a direct
 * Stop tap button, and shows high-risk action confirmations directly over the active
 * screen (instead of hiding behind the backgrounded MainActivity).
 */
object OverlayBubble {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayContainer: LinearLayout? = null
    private var statusText: TextView? = null
    private var stopButton: TextView? = null
    private var confirmationContainer: LinearLayout? = null
    private var windowManager: WindowManager? = null
    private var pulseAnimator: ValueAnimator? = null
    @Volatile private var onStopCallback: (() -> Unit)? = null

    fun canShowOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun setOnStopRequested(callback: (() -> Unit)?) {
        onStopCallback = callback
    }

    fun requestOverlayPermission(context: Context) {
        val intent = android.content.Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:${context.packageName}")
        )
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun show(context: Context, status: String = "HML Agent") {
        if (!canShowOverlay(context)) return
        mainHandler.post { showOnMain(context.applicationContext, status) }
    }

    private fun showOnMain(appContext: Context, status: String) {
        if (!canShowOverlay(appContext)) return
        val wm = windowManager ?: (appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .also { windowManager = it }
        val density = appContext.resources.displayMetrics.density

        if (overlayContainer == null) {
            val dot = View(appContext).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#2861FF"))
                }
            }
            val text = TextView(appContext).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 1
            }
            val stop = TextView(appContext).apply {
                this.text = "✕"
                setTextColor(Color.parseColor("#FF6B6B"))
                textSize = 13f
                setPadding((10 * density).toInt(), (2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
                setOnClickListener {
                    onStopCallback?.invoke()
                }
            }
            val pad = (14 * density).toInt()
            val container = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(pad, pad * 2 / 3, (10 * density).toInt(), pad * 2 / 3)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EB0B0F17"))
                    cornerRadius = 999f
                    setStroke((1.5f * density).toInt(), Color.parseColor("#2861FF"))
                }
                val dotSize = (8 * density).toInt()
                addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    marginEnd = (8 * density).toInt()
                })
                addView(text, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    weight = 1f
                })
                addView(stop, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (4 * density).toInt()
                })
                scaleX = 0.6f
                scaleY = 0.6f
                alpha = 0f
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (12 * density).toInt()
            }

            try {
                wm.addView(container, params)
            } catch (_: Exception) {
                return
            }
            overlayContainer = container
            statusText = text
            stopButton = stop
            container.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(280).setInterpolator(OvershootInterpolator(1.6f)).start()
            startPulse(dot)
        }

        val newText = "🤖 $status"
        if (statusText?.text?.toString() != newText) {
            overlayContainer?.let { view ->
                AnimatorSet().apply {
                    playSequentially(
                        ObjectAnimator.ofFloat(view, "scaleX", 1f, 1.06f).setDuration(90),
                        ObjectAnimator.ofFloat(view, "scaleX", 1.06f, 1f).setDuration(120)
                    )
                    start()
                }
            }
        }
        statusText?.text = newText
        stopButton?.visibility = if (onStopCallback != null) View.VISIBLE else View.GONE
    }

    /**
     * Displays a floating Allow / Stop confirmation card directly above the active app.
     * Returns true if shown over overlay, false if overlay permission is unavailable
     * (caller should fall back to an in-app dialog).
     */
    fun showConfirmation(
        context: Context,
        action: String,
        target: String,
        onAllow: () -> Unit,
        onStop: () -> Unit
    ): Boolean {
        if (!canShowOverlay(context)) return false
        val appContext = context.applicationContext
        mainHandler.post {
            dismissConfirmationOnMain()
            val wm = windowManager ?: (appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .also { windowManager = it }
            val density = appContext.resources.displayMetrics.density

            val title = TextView(appContext).apply {
                text = appContext.getString(R.string.agent_confirmation_title)
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val body = TextView(appContext).apply {
                text = appContext.getString(R.string.agent_confirmation_message, action, target)
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13f
                setPadding(0, (6 * density).toInt(), 0, (12 * density).toInt())
            }

            val stopBtn = TextView(appContext).apply {
                text = appContext.getString(R.string.agent_confirmation_stop)
                setTextColor(Color.parseColor("#FCA5A5"))
                textSize = 13f
                setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#33EF4444"))
                    cornerRadius = 18f * density
                }
                setOnClickListener {
                    dismissConfirmationOnMain()
                    onStop()
                }
            }
            val allowBtn = TextView(appContext).apply {
                text = appContext.getString(R.string.agent_confirmation_allow)
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding((16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt(), (8 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2861FF"))
                    cornerRadius = 18f * density
                }
                setOnClickListener {
                    dismissConfirmationOnMain()
                    onAllow()
                }
            }

            val btnRow = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(stopBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (10 * density).toInt() })
                addView(allowBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))
            }

            val card = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16 * density).toInt()
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F20F172A"))
                    cornerRadius = 20f * density
                    setStroke((1.5f * density).toInt(), Color.parseColor("#2861FF"))
                }
                addView(title)
                addView(body)
                addView(btnRow)
            }

            val width = (appContext.resources.displayMetrics.widthPixels * 0.9f).toInt()
            val params = WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (64 * density).toInt()
            }

            try {
                wm.addView(card, params)
                confirmationContainer = card
            } catch (_: Exception) {
                confirmationContainer = null
            }
        }
        return true
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun startPulse(dot: View) {
        pulseAnimator?.cancel()
        pulseAnimator = ValueAnimator.ofFloat(0.4f, 1f).apply {
            duration = 700
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { dot.alpha = it.animatedValue as Float }
            start()
        }
    }

    private fun dismissConfirmationOnMain() {
        val card = confirmationContainer ?: return
        confirmationContainer = null
        try {
            windowManager?.removeView(card)
        } catch (_: Exception) {
        }
    }

    fun hide(context: Context) {
        onStopCallback = null
        mainHandler.post {
            dismissConfirmationOnMain()
            pulseAnimator?.cancel()
            pulseAnimator = null
            val view = overlayContainer ?: return@post
            overlayContainer = null
            statusText = null
            stopButton = null
            fun remove() {
                try { windowManager?.removeView(view) } catch (_: Exception) { /* already gone */ }
            }
            try {
                view.animate().scaleX(0.6f).scaleY(0.6f).alpha(0f)
                    .setDuration(180).withEndAction { remove() }.start()
            } catch (_: Exception) {
                remove()
            }
        }
    }
}
