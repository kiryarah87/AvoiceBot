package dev.voicebot.tv

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.voicebot.tv.databinding.ActivityHelpBinding

class HelpActivity : Activity() {
    private lateinit var binding: ActivityHelpBinding
    private val categoryRows = mutableListOf<View>()
    private val categoryLabels = mutableListOf<TextView>()
    private var selected = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHelpBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.categoryList.addView(title("Справка"))
        binding.categoryList.addView(hint("Вверх и вниз — раздел. Вправо — команды. Влево — к разделам. Назад — в настройки."))
        CommandHelp.sections.forEachIndexed { index, section ->
            categoryRows += categoryRow(section.title, index)
            binding.categoryList.addView(categoryRows.last())
        }
        categoryRows.forEachIndexed { index, row ->
            row.nextFocusUpId = if (index == 0) row.id else categoryRows[index - 1].id
            row.nextFocusDownId = if (index == categoryRows.lastIndex) row.id else categoryRows[index + 1].id
        }
        select(0)
        categoryRows.first().requestFocus()
    }

    private fun select(index: Int) {
        val changed = index != selected
        selected = index
        paintCategories()
        if (!changed && binding.commandList.childCount > 0) return
        val section = CommandHelp.sections[index]
        binding.helpHeading.text = section.title
        fillCommands(section.entries)
        binding.commandScroll.scrollTo(0, 0)
    }

    private fun paintCategories() {
        categoryRows.forEachIndexed { index, row ->
            categoryLabels[index].setTextColor(
                getColor(
                    when {
                        row.hasFocus() -> R.color.ink
                        index == selected -> R.color.section
                        else -> R.color.text_primary
                    },
                ),
            )
        }
    }

    private fun fillCommands(entries: List<HelpEntry>) {
        binding.commandList.removeAllViews()
        val rows = entries.map { commandRow(it) }
        rows.forEach { row ->
            binding.commandList.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) },
            )
        }
        rows.forEachIndexed { index, row ->
            row.nextFocusUpId = if (index == 0) row.id else rows[index - 1].id
            row.nextFocusDownId = if (index == rows.lastIndex) row.id else rows[index + 1].id
        }
    }

    private fun categoryRow(title: String, index: Int): LinearLayout {
        val label = TextView(this).apply {
            text = title
            textSize = 18f
            setTextColor(getColor(R.color.text_primary))
        }
        categoryLabels += label
        return LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = getDrawable(R.drawable.bg_button)
            isFocusable = true
            isClickable = true
            isFocusableInTouchMode = true
            addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) select(index) else paintCategories()
            }
            setOnClickListener {
                select(index)
                binding.commandList.getChildAt(0)?.requestFocus()
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    val first = binding.commandList.getChildAt(0)
                    if (first != null) {
                        first.requestFocus()
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
        }
    }

    private fun commandRow(entry: HelpEntry): LinearLayout {
        val phrases = TextView(this).apply {
            text = entry.phrases.joinToString("\n")
            textSize = 20f
            setTextColor(getColor(R.color.text_primary))
        }
        val detail = TextView(this).apply {
            text = entry.detail
            textSize = 16f
            setTextColor(getColor(R.color.text_muted))
            setPadding(0, dp(4), 0, 0)
        }
        return LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = getDrawable(R.drawable.bg_button)
            isFocusable = true
            isClickable = true
            isFocusableInTouchMode = true
            val width = LinearLayout.LayoutParams.MATCH_PARENT
            addView(phrases, LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(detail, LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
            setOnFocusChangeListener { _, focused ->
                phrases.setTextColor(getColor(if (focused) R.color.ink else R.color.text_primary))
                detail.setTextColor(getColor(if (focused) R.color.ink_muted else R.color.text_muted))
            }
            setOnKeyListener { _, keyCode, event ->
                event.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                    categoryRows.getOrNull(selected)?.requestFocus() == true
            }
        }
    }

    private fun title(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(getColor(R.color.text_primary))
            textSize = 32f
            setTypeface(typeface, Typeface.BOLD)
            isFocusable = false
        }
    }

    private fun hint(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(getColor(R.color.text_muted))
            textSize = 15f
            setPadding(0, dp(8), dp(8), dp(14))
            isFocusable = false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
