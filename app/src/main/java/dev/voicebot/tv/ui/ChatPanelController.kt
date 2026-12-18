package dev.voicebot.tv.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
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
    private val main = Handler(Looper.getMainLooper())
    private val appIcons = AppIcons(root.context)
    private val cards = mutableListOf<View>()
    private val actionViews = mutableListOf<View>()
    private var actionRow: ItemCardBinding? = null
    private val cardPool = ArrayDeque<ItemCardBinding>()
    private val scrollGate = PanelScroll()
    private var scrollTask: Runnable? = null
    private var attached = false
    private var fillGen = 0
    private var fill: Fill? = null
    private var filling: List<TranscriptMessage>? = null
    private var fillingInterim: InterimReply? = null
    private var warming = false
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
        warming = false
        detach()
        speech.destroy()
    }

    /**
     * Inflates a pool of card rows while the service is warm, a couple per turn,
     * so opening a result rebinds text instead of parsing layouts.
     */
    fun prewarm() {
        if (warming) return
        warming = true
        main.post { warmStep() }
    }

    fun focusMic() {
        binding.micButton.requestFocus()
    }

    fun focusFirstCard() {
        if (fill != null) return
        focusShown(firstCardOfLatestAnswer())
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
        if (fill == null && messages == rendered && interim == renderedInterim) return
        if (fill != null && messages == filling) {
            fillingInterim = interim
            fill?.interim = interim
            return
        }
        if (messages == filling && interim == fillingInterim) return
        if (fill == null && rendered != null && messages == rendered) {
            paintInterim(interim)
            renderedInterim = interim
            return
        }
        val previous = if (fill == null) rendered else null
        val previousSize = previous?.size ?: 0
        val keepFieldFocus = binding.inputField.hasFocus()
        val added = messages.size > previousSize
        val last = messages.lastOrNull()
        val libraryBoard = last?.id?.startsWith("library-") == true
        val focus = (added || libraryBoard) &&
            last?.role == "bot" &&
            last.cards.isNotEmpty() &&
            !keepFieldFocus &&
            !speech.isListening
        startFill(messages, interim, focus)
    }

    /**
     * Binds on a later main-thread turn, newest message first, a few cards at a time.
     * Running this inside [attach] is what kept the first frame behind the whole transcript.
     */
    private fun startFill(messages: List<TranscriptMessage>, interim: InterimReply?, focus: Boolean) {
        val appending = fill == null && canAppend(rendered, renderedInterim, messages, interim)
        val jobs = if (appending) {
            val previous = rendered.orEmpty()
            PanelBind.chronological(
                messages.subList(previous.size, messages.size).map { visibleCards(it).size },
                previous.size,
            )
        } else {
            PanelBind.slices(messages.map { visibleCards(it).size })
        }
        val token = ++fillGen
        filling = messages
        fillingInterim = interim
        val job = Fill(
            token = token,
            messages = messages,
            interim = interim,
            jobs = jobs,
            mode = if (appending) PanelBind.Mode.APPEND else PanelBind.Mode.REBUILD,
            focus = focus,
        )
        fill = job
        main.post { beginFill(job) }
    }

    private fun beginFill(job: Fill) {
        if (job.token != fillGen || !attached) return
        if (job.mode == PanelBind.Mode.REBUILD) {
            cancelScroll()
            harvest(binding.messageContainer)
            clearImages(binding.messageContainer)
            binding.messageContainer.removeAllViews()
            cards.clear()
            actionViews.clear()
            cancelScroll()
            binding.messageScroll.prepareForOpen()
            placeAnchor(job)
        }
        if (job.jobs.isEmpty()) {
            finishFill(job)
        } else {
            step(job)
        }
    }

    private fun step(job: Fill) {
        if (job.token != fillGen || !attached) return
        val slice = job.jobs[job.index]
        bindSlice(job, slice)
        reindexCards()
        updateFocusChain()
        val next = job.jobs.getOrNull(job.index + 1)
        job.index += 1
        val newestFinished = slice.messageIndex == job.messages.lastIndex &&
            (next == null || next.messageIndex != slice.messageIndex)
        if (job.focus && !job.didFocus && newestFinished) {
            job.didFocus = true
            focusShown(job.focusTarget)
            scheduleFit()
        }
        if (job.index >= job.jobs.size) {
            finishFill(job)
        } else {
            main.post { step(job) }
        }
    }

    private fun finishFill(job: Fill) {
        if (job.token != fillGen || !attached) return
        if (job.messages.isEmpty()) {
            showEmpty()
        } else if (job.interim != null) {
            paintInterim(job.interim)
        } else {
            dropInterimRow()
        }
        reindexCards()
        updateFocusChain()
        rendered = job.messages
        renderedInterim = job.interim
        filling = null
        fillingInterim = null
        fill = null
        if (fillGen == job.token) fillGen = 0
        if (job.focus && !job.didFocus) {
            focusShown(job.focusTarget ?: firstCardOfLatestAnswer())
        }
        binding.messageScroll.settle()
        scheduleFit()
    }

    private fun bindSlice(job: Fill, slice: PanelBind.Slice) {
        val message = job.messages[slice.messageIndex]
        val older = job.mode == PanelBind.Mode.REBUILD && slice.messageIndex != job.messages.lastIndex
        if (message.role == "user") {
            if (slice.messageIndex !in job.placed) {
                val row = ItemMessageUserBinding.inflate(
                    LayoutInflater.from(binding.root.context),
                    binding.messageContainer,
                    false,
                )
                row.messageText.text = message.text
                place(row.root, older)
                job.placed += slice.messageIndex
                pinIfAnchor(job, slice.messageIndex, row.root)
            }
            return
        }
        val row = ensureBot(job, slice.messageIndex, message, older)
        val shown = visibleCards(message)
        if (shown.isEmpty()) return
        if (slice.cardFrom == 0) {
            row.resultsLabel.visibility = View.VISIBLE
            row.resultsLabel.text = resultsTitle(binding.root.context, message.id)
            row.cardList.visibility = View.VISIBLE
        }
        val context = binding.root.context
        var cursor = slice.cardFrom
        while (cursor < slice.cardUntil && cursor < shown.size) {
            val card = shown[cursor]
            if (card.type == "action") {
                val line = actionLine(job, slice.messageIndex, row, cursor, shown)
                while (cursor < slice.cardUntil && cursor < shown.size && shown[cursor].type == "action") {
                    val icon = addAction(context, shown[cursor])
                    line.addView(icon)
                    if (slice.messageIndex == job.messages.lastIndex && job.focusTarget == null) {
                        job.focusTarget = icon
                    }
                    cursor += 1
                }
            } else if (card.type == "hint") {
                job.actionLine = null
                row.cardList.addView(addHint(context, card.title))
                cursor += 1
            } else {
                job.actionLine = null
                val view = if (card.type == "section") {
                    addSection(context, card).also { row.cardList.addView(it) }
                } else {
                    addCard(row.cardList, card)
                }
                if (slice.messageIndex == job.messages.lastIndex && job.focusTarget == null) {
                    job.focusTarget = view
                }
                cursor += 1
            }
        }
    }

    private fun ensureBot(
        job: Fill,
        index: Int,
        message: TranscriptMessage,
        older: Boolean,
    ): ItemMessageBotBinding {
        job.botRows[index]?.let { return it }
        val row = ItemMessageBotBinding.inflate(
            LayoutInflater.from(binding.root.context),
            binding.messageContainer,
            false,
        )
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
        row.pendingSpinner.visibility = View.GONE
        row.resultsLabel.visibility = View.GONE
        row.cardList.visibility = View.GONE
        place(row.root, older)
        job.botRows[index] = row
        job.placed += index
        pinIfAnchor(job, index, row.root)
        return row
    }

    /** The latest user line is created before older history, so the first content frame is that request. */
    private fun placeAnchor(job: Fill) {
        val index = TranscriptScroll.anchorIndex(job.messages.map { it.role })
        val message = job.messages.getOrNull(index) ?: return
        if (message.role != "user" || index in job.placed) return
        val row = ItemMessageUserBinding.inflate(
            LayoutInflater.from(binding.root.context),
            binding.messageContainer,
            false,
        )
        row.messageText.text = message.text
        place(row.root, atTop = false)
        job.placed += index
        binding.messageScroll.pin(row.root)
    }

    private fun pinIfAnchor(job: Fill, index: Int, view: View) {
        if (index != TranscriptScroll.anchorIndex(job.messages.map { it.role })) return
        val scroll = binding.messageScroll
        if (job.mode == PanelBind.Mode.REBUILD || !scroll.isSettled() || scroll.isNearBottom()) {
            scroll.pin(view)
        }
    }

    private fun firstCardOfLatestAnswer(): View? {
        val container = binding.messageContainer
        for (index in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(index)
            if (child.tag == INTERIM) continue
            val card = firstFocusableCard(child)
            if (card != null) return card
        }
        return null
    }

    private fun firstFocusableCard(view: View): View? {
        if (view.tag is ResultCard && view.isFocusable) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = firstFocusableCard(view.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }

    private fun place(view: View, atTop: Boolean) {
        val container = binding.messageContainer
        if (atTop) {
            container.addView(view, 0)
            return
        }
        val interimAt = indexOfInterim()
        if (interimAt >= 0) container.addView(view, interimAt) else container.addView(view)
    }

    private fun indexOfInterim(): Int {
        val container = binding.messageContainer
        for (index in 0 until container.childCount) {
            if (container.getChildAt(index).tag == INTERIM) return index
        }
        return -1
    }

    private fun actionLine(
        job: Fill,
        messageIndex: Int,
        row: ItemMessageBotBinding,
        cursor: Int,
        shown: List<ResultCard>,
    ): LinearLayout {
        val existing = job.actionLine
        if (existing != null && job.actionMessage == messageIndex && cursor > 0 && shown[cursor - 1].type == "action") {
            return existing
        }
        val line = LinearLayout(row.root.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        row.cardList.addView(line)
        job.actionLine = line
        job.actionMessage = messageIndex
        return line
    }

    private fun visibleCards(message: TranscriptMessage): List<ResultCard> {
        if (message.role == "user") return emptyList()
        val limit = if (message.id.startsWith("library-")) 40 else CardLayout.MAX_RESULTS
        return message.cards.take(limit)
    }

    private fun reindexCards() {
        cards.clear()
        collectCards(binding.messageContainer)
    }

    private fun collectCards(view: View) {
        if (view.tag is ResultCard && view.isFocusable) cards += view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collectCards(view.getChildAt(index))
        }
    }

    private fun showEmpty() {
        val context = binding.root.context
        val empty = android.widget.TextView(context).apply {
            text = context.getString(R.string.empty_chat)
            setTextColor(context.getColor(R.color.text_secondary))
            textSize = 15f
            setPadding(0, dp(4), 0, dp(4))
        }
        binding.messageContainer.addView(empty)
    }

    private fun warmStep() {
        if (!warming) return
        if (fill != null) {
            main.post { warmStep() }
            return
        }
        val inflater = LayoutInflater.from(binding.root.context)
        var made = 0
        while (cardPool.size < PanelBind.POOL_TARGET && made < PanelBind.WARM_PER_TURN) {
            cardPool += ItemCardBinding.inflate(inflater, binding.messageContainer, false)
            made += 1
        }
        if (cardPool.size < PanelBind.POOL_TARGET) main.post { warmStep() }
    }

    private fun obtainCard(parent: LinearLayout): ItemCardBinding {
        val pooled = cardPool.removeFirstOrNull()
        if (pooled != null) {
            (pooled.root.parent as? ViewGroup)?.removeView(pooled.root)
            parent.addView(pooled.root)
            return pooled
        }
        return ItemCardBinding.inflate(LayoutInflater.from(parent.context), parent, true)
    }

    private fun cancelFill() {
        fillGen += 1
        fill = null
        filling = null
        fillingInterim = null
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

    private fun canAppend(
        previous: List<TranscriptMessage>?,
        previousInterim: InterimReply?,
        next: List<TranscriptMessage>,
        nextInterim: InterimReply?,
    ): Boolean {
        if (previousInterim != null || nextInterim != null) return false
        if (previous.isNullOrEmpty() || next.size <= previous.size) return false
        return next.subList(0, previous.size) == previous
    }

    private fun paintInterim(interim: InterimReply?) {
        if (interim == null) {
            dropInterimRow()
            return
        }
        val container = binding.messageContainer
        val last = if (container.childCount > 0) container.getChildAt(container.childCount - 1) else null
        val row = if (last?.tag == INTERIM) {
            ItemMessageBotBinding.bind(last)
        } else {
            ItemMessageBotBinding.inflate(LayoutInflater.from(container.context), container, true).also {
                it.root.tag = INTERIM
            }
        }
        row.messageText.text = interim.text
        row.messageText.visibility = View.VISIBLE
        row.botLabel.visibility = View.VISIBLE
        row.pendingSpinner.visibility = View.VISIBLE
        row.resultsLabel.visibility = View.GONE
        row.cardList.visibility = View.GONE
        binding.messageScroll.post {
            if (attached) binding.messageScroll.followGrowth()
        }
    }

    private fun dropInterimRow() {
        val container = binding.messageContainer
        if (container.childCount == 0) return
        val last = container.getChildAt(container.childCount - 1)
        if (last.tag == INTERIM) container.removeView(last)
    }

    private fun addCard(parent: LinearLayout, card: ResultCard): View {
        val row = obtainCard(parent)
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
            if (hasFocus && !binding.messageScroll.isPinning()) scrollIntoView(view)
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
            showFallback(row, card.title)
            val pkg = card.sourcePackage
            if (pkg != null) {
                applyAppPoster(row, card, pkg)
            }
            return row.root
        }
        val resolved = PosterUrls.resolve(card.imageUrl, maxOf(posterW, posterH))
        if (resolved != null) {
            row.poster.tag = resolved
            imageLoader.load(resolved, posterW, posterH) { bitmap ->
                if (row.poster.tag != resolved || !row.root.isAttachedToWindow) return@load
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
        row.sourceName.text = label
        row.sourceIcon.setImageDrawable(null)
        row.sourceIcon.visibility = View.GONE
        row.sourceName.visibility = View.VISIBLE
        val pkg = AppSources.packageName(card) ?: return
        val apply: (Bitmap?) -> Unit = { bitmap ->
            if (bitmap != null && row.root.tag == card && row.root.isAttachedToWindow) {
                row.sourceIcon.setImageBitmap(bitmap)
                row.sourceIcon.visibility = View.VISIBLE
                row.sourceIcon.contentDescription = label
                row.sourceName.visibility = View.GONE
            }
        }
        val cached = appIcons.peek(pkg)
        if (cached != null) apply(cached) else appIcons.load(pkg, apply)
    }

    private fun applyAppPoster(row: ItemCardBinding, card: ResultCard, packageName: String) {
        val apply: (Bitmap?) -> Unit = { bitmap ->
            if (bitmap != null && row.root.tag == card && row.root.isAttachedToWindow) {
                row.poster.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                row.poster.setImageBitmap(bitmap)
                row.posterFallback.visibility = View.GONE
            }
        }
        val cached = appIcons.peek(packageName)
        if (cached != null) apply(cached) else appIcons.load(packageName, apply)
    }

    private fun releasePosters() {
        cancelFill()
        cancelScroll()
        harvest(binding.messageContainer)
        clearImages(binding.messageContainer)
        binding.messageContainer.removeAllViews()
        cards.clear()
        actionViews.clear()
        actionRow = null
        rendered = null
        renderedInterim = null
    }

    private fun harvest(view: View) {
        if (view is ViewGroup) {
            for (index in view.childCount - 1 downTo 0) harvest(view.getChildAt(index))
        }
        if (!isCardRoot(view)) return
        val row = ItemCardBinding.bind(view)
        resetCard(row)
        if (cardPool.size < PanelBind.POOL_TARGET) cardPool += row
    }

    private fun isCardRoot(view: View): Boolean {
        val title = view.findViewById<View>(R.id.card_title) ?: return false
        return title.parent?.parent == view
    }

    private fun resetCard(row: ItemCardBinding) {
        cancelScroll()
        row.root.setOnClickListener(null)
        row.root.setOnLongClickListener(null)
        row.root.setOnKeyListener(null)
        row.root.setOnFocusChangeListener(null)
        row.root.tag = null
        row.root.contentDescription = null
        row.poster.setImageDrawable(null)
        row.poster.tag = null
        row.poster.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        row.sourceIcon.setImageDrawable(null)
        row.sourceIcon.visibility = View.GONE
        row.sourceName.visibility = View.GONE
        row.markWatched.setOnClickListener(null)
        row.markWatched.visibility = View.GONE
        row.removeItem.setOnClickListener(null)
        row.removeItem.visibility = View.GONE
        row.watchProgress.visibility = View.GONE
        row.watchProgress.progress = 0
        row.posterFallback.text = ""
        row.posterFallback.visibility = View.GONE
        row.cardTitle.text = ""
        row.cardSubtitle.text = ""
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

    /**
     * Posted on the main handler, not on the card. A pooled row's [View.post] stays
     * queued after [harvest] detaches it, and [ViewGroup.offsetDescendantRectToMyCoords]
     * then throws. Icon and poster callbacks capture a row too, but they return when the
     * tag or the window attachment no longer matches. [scheduleFit] reads whatever child
     * is in the container now, so it does not keep a recycled row.
     */
    private fun scrollIntoView(child: View) {
        scrollTask?.let { main.removeCallbacks(it) }
        val token = scrollGate.token()
        val task = Runnable {
            val container = binding.messageContainer
            val alive = scrollGate.allow(
                token,
                attached && child.isAttachedToWindow,
                descendsFrom(container, child),
            )
            if (!alive) return@Runnable
            val scroll = binding.messageScroll
            val rect = Rect()
            child.getDrawingRect(rect)
            try {
                container.offsetDescendantRectToMyCoords(child, rect)
            } catch (_: IllegalArgumentException) {
                return@Runnable
            }
            val extra = dp(8)
            val top = rect.top - extra
            val bottom = rect.bottom + extra
            val viewport = scroll.height
            if (viewport <= 0) return@Runnable
            val target = when {
                top < scroll.scrollY -> top
                bottom > scroll.scrollY + viewport -> bottom - viewport
                else -> return@Runnable
            }
            scroll.scrollTo(0, target.coerceAtLeast(0))
        }
        scrollTask = task
        main.post(task)
    }

    private fun cancelScroll() {
        scrollGate.cancel()
        scrollTask?.let { main.removeCallbacks(it) }
        scrollTask = null
    }

    private fun descendsFrom(ancestor: View, child: View): Boolean {
        var current: View? = child
        while (current != null) {
            if (current == ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun focusShown(view: View?) {
        if (view == null || !attached || !view.isAttachedToWindow) return
        if (!descendsFrom(binding.messageContainer, view)) return
        try {
            view.requestFocus()
        } catch (_: IllegalArgumentException) {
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

    private fun addHint(context: android.content.Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(context.getColor(R.color.text_muted))
            setPadding(0, dp(6), 0, dp(2))
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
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
        focusShown(row.markWatched)
    }

    private fun showCardActions(row: ItemCardBinding, card: ResultCard) {
        hideCardActions()
        actionRow = row
        row.sourceName.visibility = View.GONE
        row.sourceIcon.visibility = View.GONE
        row.markWatched.setImageResource(R.drawable.ic_check)
        row.removeItem.setImageResource(R.drawable.ic_trash)
        row.markWatched.visibility = View.VISIBLE
        row.removeItem.visibility = View.VISIBLE
        row.markWatched.id = View.generateViewId()
        row.removeItem.id = View.generateViewId()
        row.markWatched.nextFocusRightId = row.removeItem.id
        row.removeItem.nextFocusLeftId = row.markWatched.id
        row.markWatched.nextFocusLeftId = row.root.id
        actionViews += row.markWatched
        actionViews += row.removeItem
        focusShown(row.markWatched)
        row.markWatched.contentDescription = binding.root.context.getString(R.string.mark_watched) + " " + card.title
        row.removeItem.contentDescription = binding.root.context.getString(R.string.remove_item) + " " + card.title
    }

    private fun hideCardActions(): Boolean {
        val row = actionRow
        actionRow = null
        if (actionViews.isEmpty()) return false
        actionViews.forEach { it.visibility = View.GONE }
        actionViews.clear()
        if (row != null && row.root.isAttachedToWindow) {
            if (row.sourceIcon.drawable != null) row.sourceIcon.visibility = View.VISIBLE
            else if (!row.sourceName.text.isNullOrBlank()) row.sourceName.visibility = View.VISIBLE
        }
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
     * Opening and prepending are pinned in [TranscriptList.onLayout], before the frame draws.
     * This follow is only the small growth of a reply that is already on screen.
     */
    private fun scheduleFit() {
        val scroll = binding.messageScroll
        scroll.post {
            if (!attached) return@post
            scroll.followGrowth()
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

    private class Fill(
        val token: Int,
        val messages: List<TranscriptMessage>,
        var interim: InterimReply?,
        val jobs: List<PanelBind.Slice>,
        val mode: PanelBind.Mode,
        val focus: Boolean,
        var index: Int = 0,
        var didFocus: Boolean = false,
        var focusTarget: View? = null,
        val botRows: MutableMap<Int, ItemMessageBotBinding> = HashMap(),
        val placed: MutableSet<Int> = HashSet(),
        var actionLine: LinearLayout? = null,
        var actionMessage: Int = -1,
    )

    private companion object {
        const val INTERIM = "interim"
    }

    private fun dp(value: Int): Int {
        return (value * binding.root.resources.displayMetrics.density).toInt()
    }
}
