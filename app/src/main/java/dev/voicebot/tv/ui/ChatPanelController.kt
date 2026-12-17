package dev.voicebot.tv.ui

import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.voicebot.tv.R
import dev.voicebot.tv.databinding.ItemCardBinding
import dev.voicebot.tv.databinding.ItemMessageBotBinding
import dev.voicebot.tv.databinding.ItemMessageUserBinding
import dev.voicebot.tv.databinding.ViewChatPanelBinding
import dev.voicebot.tv.open.ContentOpener
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.protocol.TranscriptMessage
import dev.voicebot.tv.session.ChatSession
import dev.voicebot.tv.session.InterimReply
import dev.voicebot.tv.speech.SpeechInput

class ChatPanelController(
    root: View,
    private val session: ChatSession,
    private val imageLoader: ImageLoader,
    private val host: Host,
    speech: SpeechInput? = null,
) {
    interface Host {
        fun onClose()
        fun onOpenSettings()
        fun onContentOpened()
        fun submitUser(text: String)
        /** Raise the microphone foreground type before this panel starts listening. */
        fun prepareMicrophone() {}
        /** Recognition has reached [android.speech.RecognitionListener.onReadyForSpeech]. */
        fun onSpeechReady() {}
        /** A watchlist, history, or confirm card. Return true when the url was handled. */
        fun onLibrary(url: String): Boolean = false
        /** The «Список» header button. */
        fun onWatchlist() {}
        /** Long-press or MENU on a reply card: «В список». */
        fun onSaveCard(card: ResultCard) {}
    }

    private val binding = ViewChatPanelBinding.bind(root)
    private val speech = speech ?: SpeechInput(root.context)
    private val cards = mutableListOf<View>()
    private val actionViews = mutableListOf<View>()
    private var attached = false
    private var wired = false
    private var rendered: List<TranscriptMessage>? = null
    private var renderedInterim: InterimReply? = null
    private val listener = { if (attached) refresh() }

    fun attach() {
        if (attached) return
        attached = true
        binding.root.onBack = { handleBack() }
        binding.root.onVoiceKey = { onMicClicked() }
        if (!wired) {
            wired = true
            binding.micButton.setOnClickListener { onMicClicked() }
            binding.sendButton.setOnClickListener { sendField() }
            binding.listButton.setOnClickListener { host.onWatchlist() }
            binding.settingsButton.setOnClickListener { host.onOpenSettings() }
            binding.inputField.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (speech.isListening) return
                    binding.inputHint.visibility = if (s.isNullOrEmpty()) View.VISIBLE else View.INVISIBLE
                }
            })
        }
        binding.inputField.setOnFocusChangeListener { _, hasFocus ->
            binding.inputBox.isActivated = hasFocus
            val color = if (hasFocus) R.color.ink_muted else R.color.text_muted
            binding.inputHint.setTextColor(binding.root.context.getColor(color))
        }
        binding.inputField.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                sendField()
                true
            } else {
                false
            }
        }
        session.addListener(listener)
        refresh()
        focusMic()
    }

    fun detach() {
        if (!attached) return
        attached = false
        session.removeListener(listener)
        speech.stop()
        releasePosters()
        binding.levelMeter.stop()
        binding.root.onBack = null
        binding.root.onVoiceKey = null
    }

    /** Drops the recognizer. The overlay service does not call this when it only hides the panel. */
    fun release() {
        detach()
        speech.destroy()
    }

    fun focusMic() {
        binding.micButton.requestFocus()
    }

    fun focusFirstCard() {
        cards.firstOrNull()?.requestFocus()
    }

    fun activeCard(): ResultCard? {
        var view: View? = binding.root.findFocus()
        while (view != null) {
            val tag = view.tag
            if (tag is ResultCard) return tag
            view = view.parent as? View
        }
        val last = session.snapshot().lastOrNull { it.role == "bot" && it.cards.isNotEmpty() } ?: return null
        return last.cards.firstOrNull { it.type != "action" && it.type != "section" }
    }

    /** Starts recognition, or restarts it when a session is already running. */
    fun beginListening() {
        if (!attached) return
        startRecognition()
    }

    private fun handleBack(): Boolean {
        if (hideCardActions()) return true
        host.onClose()
        return true
    }

    private fun onMicClicked() {
        if (speech.isListening) {
            speech.stop()
            setMicIdle()
            return
        }
        startRecognition()
    }

    private fun startRecognition() {
        host.prepareMicrophone()
        setMicLive()
        speech.start(
            onPartial = { text ->
                binding.partialText.text = text
                binding.partialText.setTextColor(binding.root.context.getColor(R.color.text_primary))
            },
            onFinal = { text ->
                setMicIdle()
                binding.inputField.setText("")
                host.submitUser(text)
            },
            reportError = { message ->
                setMicIdle()
                session.setStatus(message)
            },
            onLevel = { level -> binding.levelMeter.setLevel(level) },
            onReady = { host.onSpeechReady() },
        )
    }

    private fun sendField() {
        val text = binding.inputField.text?.toString().orEmpty()
        if (text.isNotBlank()) binding.inputField.setText("")
        host.submitUser(text)
    }

    private fun refresh() {
        if (!attached) return
        renderStatus()
        val messages = session.snapshot().takeLast(50)
        val interim = session.interim
        if (messages == rendered && interim == renderedInterim) return
        val previousSize = rendered?.size ?: 0
        val keepFieldFocus = binding.inputField.hasFocus()
        val focusTarget = rebuild(messages, interim)
        rendered = messages
        renderedInterim = interim
        val added = messages.size > previousSize
        val last = messages.lastOrNull()
        val libraryBoard = last?.id?.startsWith("library-") == true
        if ((added || libraryBoard) && last?.role == "bot" && last.cards.isNotEmpty() && !keepFieldFocus && !speech.isListening) {
            focusTarget?.requestFocus()
        }
        scheduleFit()
    }

    private fun renderStatus() {
        val context = binding.root.context
        val text = when {
            speech.isListening -> context.getString(R.string.status_listening)
            session.hasPendingRequest() -> context.getString(R.string.status_searching)
            session.status == context.getString(R.string.waiting) -> context.getString(R.string.status_waiting_short)
            isQuietStatus(session.status) -> null
            else -> session.status
        }
        if (text.isNullOrBlank()) {
            binding.statusText.visibility = View.GONE
        } else {
            binding.statusText.visibility = View.VISIBLE
            binding.statusText.text = text
        }
    }

    private fun rebuild(messages: List<TranscriptMessage>, interim: InterimReply?): View? {
        val context = binding.root.context
        binding.messageContainer.removeAllViews()
        cards.clear()
        if (messages.isEmpty()) {
            val empty = android.widget.TextView(context).apply {
                text = context.getString(R.string.empty_chat)
                setTextColor(context.getColor(R.color.text_secondary))
                textSize = 15f
                setPadding(0, dp(4), 0, dp(4))
            }
            binding.messageContainer.addView(empty)
            updateFocusChain()
            return null
        }
        var newestCard: View? = null
        val inflater = LayoutInflater.from(context)
        messages.forEachIndexed { index, message ->
            if (message.role == "user") {
                val row = ItemMessageUserBinding.inflate(inflater, binding.messageContainer, true)
                row.messageText.text = message.text
            } else {
                val row = ItemMessageBotBinding.inflate(inflater, binding.messageContainer, true)
                if (message.text.isBlank()) {
                    row.messageText.visibility = View.GONE
                } else {
                    row.messageText.text = message.text
                }
                row.botLabel.visibility = if (message.text.isBlank() && message.cards.isEmpty()) {
                    View.GONE
                } else {
                    View.VISIBLE
                }
                val limit = if (message.id.startsWith("library-")) 40 else CardLayout.MAX_RESULTS
                val shown = message.cards.take(limit)
                row.pendingSpinner.visibility = View.GONE
                if (shown.isEmpty()) {
                    row.resultsLabel.visibility = View.GONE
                    row.cardList.visibility = View.GONE
                } else {
                    row.resultsLabel.visibility = View.VISIBLE
                    row.resultsLabel.text = resultsTitle(context, message.id)
                    row.cardList.visibility = View.VISIBLE
                    var cursor = 0
                    while (cursor < shown.size) {
                        val card = shown[cursor]
                        if (card.type == "action") {
                            val line = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = android.view.Gravity.CENTER_VERTICAL
                            }
                            while (cursor < shown.size && shown[cursor].type == "action") {
                                val icon = addAction(context, shown[cursor])
                                line.addView(icon)
                                cards += icon
                                if (index == messages.lastIndex && newestCard == null) newestCard = icon
                                cursor += 1
                            }
                            row.cardList.addView(line)
                        } else {
                            val view = if (card.type == "section") addSection(context, card) else addCard(inflater, row.cardList, card)
                            if (card.type == "section") row.cardList.addView(view)
                            cards += view
                            if (index == messages.lastIndex && newestCard == null) newestCard = view
                            cursor += 1
                        }
                    }
                }
            }
        }
        if (interim != null) {
            val row = ItemMessageBotBinding.inflate(inflater, binding.messageContainer, true)
            row.messageText.text = interim.text
            row.messageText.visibility = View.VISIBLE
            row.botLabel.visibility = View.VISIBLE
            row.pendingSpinner.visibility = View.VISIBLE
            row.resultsLabel.visibility = View.GONE
            row.cardList.visibility = View.GONE
        }
        updateFocusChain()
        return newestCard
    }

    private fun addCard(inflater: LayoutInflater, parent: LinearLayout, card: ResultCard): View {
        val row = ItemCardBinding.inflate(inflater, parent, true)
        val context = parent.context
        row.cardTitle.text = card.title
        row.cardSubtitle.text = card.subtitle.orEmpty()
        row.cardSubtitle.visibility = if (card.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        val source = AppSources.shortName(card.type, AppSources.packageName(card))
        row.root.tag = card
        row.root.contentDescription = listOf(card.title, card.subtitle, source)
            .filter { !it.isNullOrBlank() }
            .joinToString(". ")
        row.root.id = View.generateViewId()
        row.root.setOnClickListener { openCard(card) }
        row.root.setOnFocusChangeListener { view, hasFocus ->
            if (hasFocus) scrollIntoView(view)
        }
        val progress = query(card.openUrl, "p")?.toIntOrNull()
        if (progress != null) {
            row.watchProgress.visibility = View.VISIBLE
            row.watchProgress.progress = progress.coerceIn(0, 100)
        } else {
            row.watchProgress.visibility = View.GONE
        }
        val watchCard = card.openUrl.orEmpty().startsWith("library://watch/")
        val canSave = !watchCard && card.type != "action" && card.type != "section" &&
            !card.openUrl.orEmpty().startsWith("library://")
        if (watchCard || canSave) {
            row.root.setOnLongClickListener {
                if (canSave) showSaveAction(row, card) else showCardActions(row, card)
                true
            }
            row.root.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                    if (canSave) showSaveAction(row, card) else showCardActions(row, card)
                    true
                } else {
                    false
                }
            }
        }
        if (watchCard) {
            row.markWatched.setOnClickListener {
                hideCardActions()
                host.onLibrary("library://watched/${idOf(card.openUrl)}")
            }
            row.removeItem.setOnClickListener {
                hideCardActions()
                host.onLibrary("library://delete/${idOf(card.openUrl)}")
            }
        }
        bindSource(row, card, source)
        if (query(card.openUrl, "open") == "1") {
            row.sourceIcon.setImageResource(R.drawable.ic_play)
            row.sourceIcon.visibility = View.VISIBLE
            row.sourceIcon.contentDescription = context.getString(R.string.open_title)
            row.sourceName.visibility = View.GONE
        }
        val (posterW, posterH) = posterPx(card.type)
        size(row.posterWell, posterW, posterH)
        showFallback(row, null)
        if (card.type.equals("app", ignoreCase = true)) {
            val icon = card.sourcePackage?.let { loadIcon(it) }
            if (icon != null) {
                row.poster.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                row.poster.setImageDrawable(icon)
                row.posterFallback.visibility = View.GONE
            } else {
                showFallback(row, card.title)
            }
            return row.root
        }
        val resolved = PosterUrls.resolve(card.imageUrl, maxOf(posterW, posterH))
        if (resolved != null) {
            row.poster.tag = resolved
            imageLoader.load(resolved, posterW, posterH) { bitmap ->
                if (row.poster.tag != resolved) return@load
                if (bitmap != null) {
                    row.poster.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    row.poster.setImageBitmap(bitmap)
                    row.posterFallback.visibility = View.GONE
                } else {
                    showFallback(row, card.title)
                }
            }
        } else {
            showFallback(row, card.title)
        }
        return row.root
    }

    private fun bindSource(row: ItemCardBinding, card: ResultCard, label: String) {
        val icon = AppSources.packageName(card)?.let { loadIcon(it) }
        if (icon != null) {
            row.sourceIcon.setImageDrawable(icon)
            row.sourceIcon.visibility = View.VISIBLE
            row.sourceIcon.contentDescription = label
            row.sourceName.visibility = View.GONE
        } else {
            row.sourceIcon.visibility = View.GONE
            row.sourceName.visibility = View.VISIBLE
            row.sourceName.text = label
        }
    }

    private fun loadIcon(packageName: String): Drawable? {
        val manager = binding.root.context.packageManager
        return try {
            manager.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun releasePosters() {
        clearImages(binding.messageContainer)
        binding.messageContainer.removeAllViews()
        cards.clear()
        actionViews.clear()
        rendered = null
    }

    private fun clearImages(view: View) {
        if (view is android.widget.ImageView) view.setImageDrawable(null)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) clearImages(view.getChildAt(index))
        }
    }

    private fun showFallback(row: ItemCardBinding, title: String?) {
        row.poster.setImageDrawable(null)
        if (title.isNullOrBlank()) {
            row.posterFallback.text = ""
            row.posterFallback.visibility = View.GONE
        } else {
            row.posterFallback.text = title
            row.posterFallback.visibility = View.VISIBLE
        }
    }

    private fun scrollIntoView(child: View) {
        val scroll = binding.messageScroll
        child.post {
            if (!attached) return@post
            val rect = Rect()
            child.getDrawingRect(rect)
            binding.messageContainer.offsetDescendantRectToMyCoords(child, rect)
            val extra = dp(8)
            val top = rect.top - extra
            val bottom = rect.bottom + extra
            val viewport = scroll.height
            if (viewport <= 0) return@post
            val target = when {
                top < scroll.scrollY -> top
                bottom > scroll.scrollY + viewport -> bottom - viewport
                else -> return@post
            }
            scroll.scrollTo(0, target.coerceAtLeast(0))
        }
    }

    private fun openCard(card: ResultCard) {
        val url = card.openUrl.orEmpty()
        if (url.startsWith("library://")) {
            if (!host.onLibrary(url)) {
                session.setStatus(binding.root.context.getString(R.string.open_failed))
            }
            return
        }
        val context = binding.root.context
        val opened = ContentOpener.open(context, card)
        if (opened) {
            host.onContentOpened()
        } else {
            session.setStatus(context.getString(R.string.open_failed))
            Toast.makeText(context, R.string.open_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun updateFocusChain() {
        val above = cards.firstOrNull()?.id ?: binding.micButton.id
        val belowCards = cards.lastOrNull()?.id ?: binding.settingsButton.id
        binding.listButton.nextFocusRightId = binding.settingsButton.id
        binding.listButton.nextFocusLeftId = binding.listButton.id
        binding.listButton.nextFocusUpId = binding.listButton.id
        binding.listButton.nextFocusDownId = above
        binding.settingsButton.nextFocusLeftId = binding.listButton.id
        binding.settingsButton.nextFocusDownId = above
        binding.settingsButton.nextFocusUpId = binding.settingsButton.id
        binding.micButton.nextFocusRightId = binding.inputField.id
        binding.micButton.nextFocusUpId = belowCards
        binding.micButton.nextFocusDownId = binding.micButton.id
        binding.inputField.nextFocusLeftId = binding.micButton.id
        binding.inputField.nextFocusRightId = binding.sendButton.id
        binding.inputField.nextFocusUpId = belowCards
        binding.inputField.nextFocusDownId = binding.micButton.id
        binding.sendButton.nextFocusLeftId = binding.inputField.id
        binding.sendButton.nextFocusUpId = belowCards
        binding.sendButton.nextFocusDownId = binding.sendButton.id
        cards.forEachIndexed { index, view ->
            val previous = cards.getOrNull(index - 1)
            val next = cards.getOrNull(index + 1)
            val action = (view.tag as? ResultCard)?.type == "action"
            if (action) {
                view.nextFocusLeftId = if (previous != null && (previous.tag as? ResultCard)?.type == "action") previous.id else view.id
                view.nextFocusRightId = if (next != null && (next.tag as? ResultCard)?.type == "action") next.id else view.id
                val aboveCard = cards.take(index).lastOrNull { (it.tag as? ResultCard)?.type != "action" }
                val belowCard = cards.drop(index + 1).firstOrNull { (it.tag as? ResultCard)?.type != "action" }
                view.nextFocusUpId = aboveCard?.id ?: binding.settingsButton.id
                view.nextFocusDownId = belowCard?.id ?: binding.micButton.id
            } else {
                view.nextFocusUpId = if (index == 0) binding.settingsButton.id else cards[index - 1].id
                view.nextFocusDownId = if (index == cards.lastIndex) binding.micButton.id else cards[index + 1].id
                view.nextFocusLeftId = view.id
                view.nextFocusRightId = view.id
            }
        }
    }

    private fun resultsTitle(context: android.content.Context, id: String): String {
        return when (id) {
            "library-resume" -> context.getString(R.string.continue_row)
            "library-history" -> context.getString(R.string.history_label)
            "library-watch", "library-pick" -> context.getString(R.string.watchlist_title)
            "library-new" -> context.getString(R.string.new_episodes)
            else -> context.getString(R.string.results_label)
        }
    }

    private fun addAction(context: android.content.Context, card: ResultCard): ImageView {
        val size = dp(36)
        val gap = dp(8)
        return ImageView(context).apply {
            tag = card
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = gap }
            setPadding(dp(7), dp(7), dp(7), dp(7))
            setBackgroundResource(R.drawable.bg_icon_focus)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(if (card.openUrl.orEmpty().contains("-no")) R.drawable.ic_close else R.drawable.ic_check)
            imageTintList = android.content.res.ColorStateList.valueOf(context.getColor(R.color.icon_on_focus))
            contentDescription = card.title.ifBlank { context.getString(R.string.confirm_yes) }
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { openCard(card) }
        }
    }

    private fun addSection(context: android.content.Context, card: ResultCard): TextView {
        return TextView(context).apply {
            tag = card
            id = View.generateViewId()
            text = card.title
            textSize = 13f
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(0, dp(8), 0, dp(4))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            contentDescription = card.title
            setOnClickListener { openCard(card) }
        }
    }

    private fun showSaveAction(row: ItemCardBinding, card: ResultCard) {
        hideCardActions()
        row.markWatched.setImageResource(R.drawable.ic_star)
        row.markWatched.visibility = View.VISIBLE
        row.removeItem.visibility = View.GONE
        row.markWatched.id = View.generateViewId()
        row.markWatched.nextFocusLeftId = row.root.id
        actionViews += row.markWatched
        row.markWatched.contentDescription = binding.root.context.getString(R.string.save_to_list)
        row.markWatched.setOnClickListener {
            hideCardActions()
            host.onSaveCard(card)
        }
        row.markWatched.requestFocus()
    }

    private fun showCardActions(row: ItemCardBinding, card: ResultCard) {
        hideCardActions()
        row.markWatched.setImageResource(R.drawable.ic_check)
        row.markWatched.visibility = View.VISIBLE
        row.removeItem.visibility = View.VISIBLE
        row.markWatched.id = View.generateViewId()
        row.removeItem.id = View.generateViewId()
        row.markWatched.nextFocusRightId = row.removeItem.id
        row.removeItem.nextFocusLeftId = row.markWatched.id
        row.markWatched.nextFocusLeftId = row.root.id
        actionViews += row.markWatched
        actionViews += row.removeItem
        row.markWatched.requestFocus()
        row.markWatched.contentDescription = binding.root.context.getString(R.string.mark_watched) + " " + card.title
    }

    private fun hideCardActions(): Boolean {
        if (actionViews.isEmpty()) return false
        actionViews.forEach { it.visibility = View.GONE }
        actionViews.clear()
        return true
    }

    private fun query(url: String?, key: String): String? {
        val raw = url?.substringAfter('?', "") ?: return null
        if (raw.isEmpty()) return null
        return raw.split('&').firstNotNullOfOrNull { part ->
            val bits = part.split('=', limit = 2)
            if (bits.size == 2 && bits[0] == key) bits[1] else null
        }
    }

    private fun idOf(url: String?): String {
        return url.orEmpty().substringAfterLast('/').substringBefore('?')
    }

    private fun setMicLive() {
        val context = binding.root.context
        binding.micButton.isActivated = true
        binding.inputHint.visibility = View.GONE
        binding.inputField.visibility = View.INVISIBLE
        binding.inputField.isFocusable = false
        binding.listenRow.visibility = View.VISIBLE
        binding.partialText.text = context.getString(R.string.status_listening)
        binding.partialText.setTextColor(context.getColor(R.color.text_muted))
        binding.levelMeter.start()
        renderStatus()
    }

    private fun setMicIdle() {
        binding.micButton.isActivated = false
        binding.levelMeter.stop()
        binding.listenRow.visibility = View.GONE
        binding.inputField.visibility = View.VISIBLE
        binding.inputField.isFocusable = true
        binding.inputField.isFocusableInTouchMode = true
        val empty = binding.inputField.text.isNullOrEmpty()
        binding.inputHint.visibility = if (empty) View.VISIBLE else View.INVISIBLE
        renderStatus()
    }

    /**
     * A short transcript stays at scroll 0, so the first line is not pushed
     * under the header. A longer one opens on the start of the latest message.
     */
    private fun scheduleFit() {
        binding.root.post {
            if (!attached) return@post
            val scroll = binding.messageScroll
            val container = binding.messageContainer
            if (scroll.height <= 0 || container.childCount == 0) return@post
            val child = container.getChildAt(container.childCount - 1)
            scroll.scrollTo(0, TranscriptScroll.offset(scroll.height, container.height, child.top))
        }
    }

    private fun isQuietStatus(status: String): Boolean {
        val context = binding.root.context
        if (status == context.getString(R.string.status_ready)) return true
        val marker = context.getString(R.string.results_ready, 0).substringBefore('0')
        return marker.isNotEmpty() && status.startsWith(marker)
    }

    private fun posterPx(type: String): Pair<Int, Int> {
        val (widthDp, heightDp) = CardLayout.posterDp(type)
        return dp(widthDp) to dp(heightDp)
    }

    private fun size(view: View, width: Int, height: Int) {
        val params = view.layoutParams
        params.width = width
        params.height = height
        view.layoutParams = params
    }

    private fun dp(value: Int): Int {
        return (value * binding.root.resources.displayMetrics.density).toInt()
    }
}
