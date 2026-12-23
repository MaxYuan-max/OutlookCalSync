package com.maxyuan.outlookcalsync

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.toColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import kotlin.math.roundToInt

/** Common chrome for the three mail screens. No calendar palette or theme dependencies. */
abstract class MailScreen : Activity() {
    protected val night by lazy {
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
    private val colors by lazy { MailColors(night) }
    protected val paper by lazy { colors.paper.toColorInt() }
    protected val ink by lazy { colors.ink.toColorInt() }
    protected val secondary by lazy { colors.secondary.toColorInt() }
    protected val muted by lazy { colors.muted.toColorInt() }
    protected val rule by lazy { colors.rule.toColorInt() }
    protected val wash by lazy { colors.wash.toColorInt() }
    protected val accent by lazy { colors.accent.toColorInt() }
    protected val selectedBg by lazy { colors.selectedBg.toColorInt() }
    protected val danger by lazy { colors.danger.toColorInt() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    protected fun showScreen(root: LinearLayout, hideWhenShort: List<View> = emptyList()) {
        root.setBackgroundColor(paper)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            val gutter = ((resources.displayMetrics.widthPixels - bars.left - bars.right - dp(800)) / 2)
                .coerceAtLeast(0)
            view.setPadding(bars.left + gutter, bars.top, bars.right + gutter, bars.bottom)
            val height = (view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels)
            val typing = insets.isVisible(WindowInsetsCompat.Type.ime())
            hideWhenShort.forEach { it.isVisible = !typing || height - bars.top - bars.bottom >= dp(330) }
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
    }

    protected fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
    protected fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    protected fun fillWidth() = LayoutParams(0, WRAP_CONTENT, 1f)
    protected fun fillHeight() = LayoutParams(MATCH_PARENT, 0, 1f)
    protected fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    protected fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    protected fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    protected fun line() = View(this).apply {
        setBackgroundColor(rule)
        layoutParams = LayoutParams(MATCH_PARENT, dp(1))
    }

    protected fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    protected fun ripple(color: Int = Color.TRANSPARENT, radius: Int = 0) =
        RippleDrawable(ColorStateList.valueOf(if (night) 0x339BC2FF else 0x22175AD4),
            shape(color, radius), shape(Color.WHITE, radius))

    protected fun label(value: String, size: Float, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

    protected fun symbol(res: Int, color: Int, size: Int) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(color)
        layoutParams = LayoutParams(dp(size), dp(size))
    }

    protected fun action(res: Int, description: String, onClick: (View) -> Unit) =
        ImageButton(this).apply {
            setImageResource(res)
            setColorFilter(ink)
            contentDescription = description
            tooltipText = description
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ripple(radius = 24)
            layoutParams = LayoutParams(dp(48), dp(48))
            pad(13, 13)
            setOnClickListener(onClick)
        }

    protected fun primaryButton(title: String, onClick: () -> Unit) =
        label(title, 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = ripple("#175AD4".toColorInt(), 15)
            minimumHeight = dp(50)
            pad(18, 10)
            isFocusable = true
            setOnClickListener { onClick() }
        }

    protected fun tab(title: String, count: Int, active: Boolean, onClick: () -> Unit): View {
        val content = row().apply {
            minimumHeight = dp(45)
            gravity = Gravity.CENTER
            pad(6, 0)
            addView(label(title, 15f, if (active) accent else secondary, active).apply {
                maxWidth = dp(168)
            })
            if (count > 0) addView(label("$count", 12f, if (active) paper else secondary, true).apply {
                background = shape(if (active) accent else wash, 10)
                gravity = Gravity.CENTER
                minWidth = dp(20)
                minHeight = dp(20)
                pad(6, 1)
                layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) }
            })
        }
        return column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            pad(9, 0)
            addView(content)
            addView(View(context).apply {
                background = shape(if (active) accent else Color.TRANSPARENT, 2)
            }, MATCH_PARENT, dp(3))
            background = ripple()
            isSelected = active
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /** Search survives list refreshes. The optional trailing filter stays reachable while typing. */
    protected fun searchField(hintText: String, initial: String, trailing: View? = null, onQuery: (String) -> Unit): LinearLayout {
        val field = EditText(this).apply {
            id = R.id.mail_query
            isSaveEnabled = false
            background = null
            hint = hintText
            setHintTextColor(muted)
            setTextColor(ink)
            textSize = 15f
            pad(10, 6)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(initial)
            setSelection(length())
            setOnEditorActionListener { _, id, _ ->
                if (id != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
                hideKeyboard()
                true
            }
        }
        val clear = action(R.drawable.mail_clear, "清除搜索") { field.text.clear() }
        clear.isVisible = initial.isNotEmpty()
        field.doAfterTextChanged {
            clear.isVisible = !it.isNullOrEmpty()
            onQuery(it.toString())
        }
        return row().apply {
            background = shape(wash, 15)
            minimumHeight = dp(48)
            setPadding(dp(14), 0, 0, 0)
            layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(dp(16), dp(4), dp(16), dp(6))
            }
            addView(symbol(R.drawable.mail_search, muted, 20))
            addView(field, fillWidth())
            addView(clear)
            if (trailing != null) {
                addView(line(), dp(1), dp(22))
                addView(trailing)
            }
            setOnClickListener {
                field.requestFocus()
                getSystemService(InputMethodManager::class.java).showSoftInput(field, 0)
            }
        }
    }

    protected fun hideKeyboard() {
        val focused = currentFocus ?: return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }
}
