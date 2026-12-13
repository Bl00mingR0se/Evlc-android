package org.videolan.vlc.gui.addons

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import org.videolan.vlc.addons.AddonColors
import org.videolan.vlc.addons.UiNode
import org.videolan.vlc.addons.UiSpacerSize
import org.videolan.vlc.addons.UiTextStyle

/**
 * Turns the screen description of an add-on ([UiNode]) into the views of the app. The add-on never gets a view: it only
 * describes what it wants, and everything on the screen is a plain widget of the app painted with [colors].
 * [onAction] is called with the id of a button, list entry or switch that the user used (and, for a switch, the new state).
 * Text that the user typed into a field is kept when the add-on draws its screen again, unless the add-on changed the text
 * that the field starts with.
 */
class AddonUiRenderer(
        private val context: Context,
        private val colors: AddonColors,
        private val onAction: (String, Boolean?) -> Unit,
) {
    /** The text fields of the screen that was built last, by id */
    val inputs = LinkedHashMap<String, EditText>()

    private val startValues = HashMap<String, String>()
    private var keptTexts = HashMap<String, String>()
    private var keptStarts = HashMap<String, String>()

    fun build(root: UiNode): View {
        keptTexts = HashMap()
        for ((id, field) in inputs) keptTexts[id] = field.text.toString()
        keptStarts = HashMap(startValues)
        inputs.clear()
        startValues.clear()
        return view(root)
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun view(node: UiNode): View = when (node) {
        is UiNode.Column -> linear(node.children, LinearLayout.VERTICAL)
        is UiNode.Row -> linear(node.children, LinearLayout.HORIZONTAL)
        is UiNode.Text -> text(node)
        is UiNode.Button -> button(node)
        is UiNode.Input -> input(node)
        is UiNode.Switch -> switch(node)
        is UiNode.ItemList -> itemList(node)
        is UiNode.Divider -> divider()
        is UiNode.Spacer -> spacer(node)
        is UiNode.Progress -> progress(node)
    }

    private fun linear(children: List<UiNode>, orientation: Int): View {
        val box = LinearLayout(context)
        box.orientation = orientation
        for ((index, child) in children.withIndex()) {
            val params = if (orientation == LinearLayout.VERTICAL) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            if (index > 0) {
                if (orientation == LinearLayout.VERTICAL) params.topMargin = dp(8) else params.marginStart = dp(8)
            }
            box.addView(view(child), params)
        }
        return box
    }

    private fun text(node: UiNode.Text): View {
        val label = TextView(context)
        label.text = node.text
        when (node.style) {
            UiTextStyle.TITLE -> {
                label.textSize = 22f
                label.setTypeface(label.typeface, Typeface.BOLD)
                label.setTextColor(colors.text)
            }
            UiTextStyle.SUBTITLE -> {
                label.textSize = 16f
                label.setTypeface(label.typeface, Typeface.BOLD)
                label.setTextColor(colors.text)
            }
            UiTextStyle.BODY -> {
                label.textSize = 14f
                label.setTextColor(colors.text)
            }
            UiTextStyle.CAPTION -> {
                label.textSize = 12f
                label.setTextColor(colors.textSecondary)
            }
        }
        return label
    }

    private fun button(node: UiNode.Button): View {
        val button = MaterialButton(context)
        button.text = node.text
        button.isAllCaps = false
        button.backgroundTintList = ColorStateList.valueOf(colors.primary)
        button.setTextColor(colors.onPrimary)
        button.setOnClickListener { onAction(node.id, null) }
        return button
    }

    private fun input(node: UiNode.Input): View {
        val field = EditText(context)
        field.hint = node.hint
        val kept = keptTexts[node.id]
        val shown = if (kept != null && keptStarts[node.id] == node.value) kept else node.value
        field.setText(shown)
        field.setTextColor(colors.text)
        field.setHintTextColor(colors.textSecondary)
        field.backgroundTintList = ColorStateList.valueOf(colors.textSecondary)
        if (node.multiline) {
            field.inputType = (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
            field.minLines = 3
            field.gravity = (Gravity.TOP or Gravity.START)
        } else {
            field.inputType = InputType.TYPE_CLASS_TEXT
            field.maxLines = 1
        }
        inputs[node.id] = field
        startValues[node.id] = node.value
        return field
    }

    private fun switch(node: UiNode.Switch): View {
        val toggle = SwitchCompat(context)
        toggle.text = node.text
        toggle.setTextColor(colors.text)
        toggle.isChecked = node.checked
        toggle.setOnCheckedChangeListener { _, checked -> onAction(node.id, checked) }
        return toggle
    }

    private fun itemList(node: UiNode.ItemList): View {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        val ripple = TypedValue()
        val hasRipple = context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true) && ripple.resourceId != 0
        val last = node.items.size - 1
        for ((index, item) in node.items.withIndex()) {
            val row = LinearLayout(context)
            row.orientation = LinearLayout.VERTICAL
            row.setBackgroundColor(colors.surface)
            row.setPadding(dp(12), dp(10), dp(12), dp(10))
            val title = TextView(context)
            title.text = item.title
            title.textSize = 16f
            title.setTextColor(colors.text)
            row.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (item.subtitle.isNotEmpty()) {
                val subtitle = TextView(context)
                subtitle.text = item.subtitle
                subtitle.textSize = 13f
                subtitle.setTextColor(colors.textSecondary)
                row.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            row.isClickable = true
            row.isFocusable = true
            if (hasRipple) row.foreground = ContextCompat.getDrawable(context, ripple.resourceId)
            row.setOnClickListener { onAction(item.id, null) }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (index < last) {
                val line = View(context)
                line.setBackgroundColor(colors.divider)
                line.minimumHeight = dp(1)
                box.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        return box
    }

    private fun divider(): View {
        val line = View(context)
        line.setBackgroundColor(colors.divider)
        line.minimumHeight = dp(1)
        return line
    }

    private fun spacer(node: UiNode.Spacer): View {
        val gap = View(context)
        gap.minimumHeight = when (node.size) {
            UiSpacerSize.SMALL -> dp(4)
            UiSpacerSize.MEDIUM -> dp(12)
            UiSpacerSize.LARGE -> dp(24)
        }
        return gap
    }

    private fun progress(node: UiNode.Progress): View {
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        bar.progressTintList = ColorStateList.valueOf(colors.primary)
        bar.indeterminateTintList = ColorStateList.valueOf(colors.primary)
        val value = node.value
        if (value == null) {
            bar.isIndeterminate = true
        } else {
            bar.isIndeterminate = false
            bar.max = 1000
            bar.progress = (value * 1000f).toInt()
        }
        return bar
    }
}
