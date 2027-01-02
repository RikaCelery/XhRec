// Quick-delete view: one filmstrip per recording, a preview of the frame the indicator
// points at, and a no-confirm batch delete of everything ticked.
//
// Every gesture moves the *indicator*, never the strip: a click or drag places it
// absolutely, the wheel nudges it, and the strip only scrolls once the indicator reaches
// the edge margin (see ./store.js for the model). Hovering a row makes it active without
// changing the frame, which is what keeps a stray pointer from scrubbing the preview.
import { ref, computed, onMounted, onUnmounted, watch, nextTick } from 'vue'
import { quickStore, DENSITIES, EDGE_FRACTION, EDGE_MIN_PX } from './store.js'

function pad(n, width = 2) { return String(n).padStart(width, '0') }

/** `H:MM:SS.mmm`, matching the editor's transport readout. */
function tc(seconds) {
    const total = Math.max(0, Number(seconds) || 0)
    const hours = Math.floor(total / 3600)
    const minutes = Math.floor((total % 3600) / 60)
    const secs = Math.floor(total % 60)
    const millis = Math.floor((total - Math.floor(total)) * 1000)
    return `${hours}:${pad(minutes)}:${pad(secs)}.${pad(millis, 3)}`
}

/** `M:SS` / `H:MM:SS`, for row metadata and cell labels. */
function fmtDur(seconds) {
    const total = Math.round(Number(seconds) || 0)
    const hours = Math.floor(total / 3600)
    const minutes = Math.floor((total % 3600) / 60)
    const secs = total % 60
    return hours ? `${hours}:${pad(minutes)}:${pad(secs)}` : `${minutes}:${pad(secs)}`
}

function fmtSize(bytes) {
    const value = Number(bytes) || 0
    if (value >= 1 << 30) return (value / (1 << 30)).toFixed(1) + ' GB'
    if (value >= 1 << 20) return (value / (1 << 20)).toFixed(1) + ' MB'
    if (value >= 1 << 10) return (value / (1 << 10)).toFixed(0) + ' KB'
    return value + ' B'
}

export default {
    setup() {
        const store = quickStore()
        const lib = store.lib

        const previewEl = ref(null)
        const rowsEl = ref(null)
        const strips = new Map()
        const observed = new Map()
        let stripObserver = null
        let rowObserver = null
        let rafId = 0
        let dragState = null
        let pointerPosition = 0
        let wheelAt = 0
        let wheelMul = 1
        let keyAt = 0
        let keyMul = 1
        let filterTimer = null
        let hls = null

        const dateFilter = ref('')
        const searchDraft = ref(lib.q.value)

        const items = lib.items
        // One source of truth for density: the store owns it (and persists it), and either
        // a second ref here or a template that reads a stale copy is how the row heights and
        // the extraction step end up disagreeing.
        const rowHeight = computed(() => Math.max(36, Math.round(store.density.value * 9 / 16)))
        const activeItem = computed(() => items.value.find(it => it.id === store.activeId.value) || null)
        const checkedList = computed(() => lib.checkedItems())
        const checkedBytes = computed(() => lib.pendingBytes(checkedList.value))
        // The shared list filter: the editor's sidebar has the same control, and "what am I
        // about to delete" should not mean two different things on two pages.
        const visibleRows = lib.visibleItems
        /**
         * The frame the preview should be showing.
         *
         * Only the target: what is *displayed* is one successful load behind, because a moving
         * indicator changes this many times a second and swapping `<img src>` on every change
         * cancels the previous request every time. A trackpad pan therefore ended with every
         * frame cancelled and an empty panel.
         */
        const previewTarget = computed(() => {
            const item = activeItem.value
            if (!item || store.playing.value) return ''
            return store.previewUrl(item)
        })
        /** What the preview element shows: the last frame that actually loaded. */
        const previewShown = ref('')
        let previewTimer = null
        let previewPending = ''
        let previewLoader = null
        let previewAttempts = 0
        /**
         * How long a target must hold still before it is fetched.
         *
         * Long enough that a pan produces a handful of requests instead of one per event,
         * short enough that stopping feels immediate.
         */
        const PREVIEW_SETTLE_MS = 120

        function displayPreview(url) {
            previewPending = url
            if (previewTimer || !url) return
            previewTimer = setTimeout(() => {
                previewTimer = null
                fetchPreview(previewPending)
            }, PREVIEW_SETTLE_MS)
        }

        function fetchPreview(url) {
            if (!url) return
            if (previewLoader) previewLoader.src = ''      // cancel the superseded request
            const loader = new Image()
            previewLoader = loader
            loader.onload = () => {
                if (previewPending !== url) return
                previewShown.value = url
                previewAttempts = 0
            }
            loader.onerror = () => {
                if (previewPending !== url) return
                // A frame can fail while the host is busy (a scan, another extraction); retry
                // a couple of times, and otherwise keep the previous frame on screen rather
                // than replacing it with a broken image.
                if (previewAttempts >= 2) return
                previewAttempts++
                setTimeout(() => { if (previewPending === url) fetchPreview(url) }, 500)
            }
            loader.src = url
        }

        watch(previewTarget, (url) => {
            if (!url) { previewShown.value = ''; return }
            displayPreview(url)
        }, { immediate: true })
        /**
         * Failures as one block of text.
         *
         * Deliberately computed here rather than `join('\n')` in the template: inside a JS
         * template literal that escape becomes a real newline, which lands inside a Vue
         * expression and throws `Invalid or unexpected token` at mount — the page stays
         * blank even though every module imports cleanly. `check-modules.py` now rejects
         * escapes in templates outright.
         */
        const failureText = computed(() => store.deleteFailures.value.join('\n'))
        const previewTime = computed(() => {
            const item = activeItem.value
            if (!item) return 0
            if (store.playing.value) return store.playhead.value
            // The displayed frame's own timestamp, so the overlay never claims a moment the
            // picture is not from (a throttled preview lags the indicator by one load).
            const shown = /[?&]t=([0-9.]+)/.exec(previewShown.value)
            return shown ? Number(shown[1]) : store.row(item.id).t
        })

        // ------------------------------------------------------------ row helpers
        function rowOf(item) { return store.row(item.id) }
        function stripCells(item) { return store.cells(item) }
        function offsetOfRow(item, t) { return store.offsetOf(item, t) }
        function indicatorOf(item) { return store.offsetOf(item, store.row(item.id).t) }
        function pctOf(item) {
            const duration = store.durationOf(item)
            if (!(duration > 0)) return 0
            return Math.min(100, Math.max(0, store.row(item.id).t / duration * 100))
        }

        // ------------------------------------------------------------ wheel & keys
        /**
         * Mouse acceleration: repeated notches and held arrow keys ramp up, and a pause
         * resets. Without it, crossing a six-hour recording ten percent of a window per
         * notch is a hundred wheel turns.
         */
        function accelerated(last, mul, now) {
            if (now - last < 60) return [now, Math.min(16, mul * 2)]
            return [now, 1]
        }

        /**
         * A trackpad reports small, often fractional deltas and usually some horizontal
         * component; a mouse wheel reports whole "notches" (100/120 in Chrome). The choice
         * only decides between "proportional to the gesture" and "one notch", so a
         * misjudgement changes the step size, not the control — and Shift/Alt give explicit
         * coarse and fine steps either way.
         */
        function isTrackpad(e) {
            return e.deltaMode === 0 &&
                (Math.abs(e.deltaY) < 50 || !Number.isInteger(e.deltaY) || e.deltaX !== 0)
        }

        function onWheel(item, e) {
            e.preventDefault()
            store.activate(item.id)
            const state = store.row(item.id)
            if (e.ctrlKey || e.metaKey) {
                // Trackpad pinch-zoom arrives here too, with ctrlKey set.
                store.zoomBy(item, e.deltaY < 0 ? 1.25 : 1 / 1.25)
                return
            }
            const span = store.windowSeconds(item)
            const direction = Math.sign(e.deltaY || e.deltaX) || 1
            if (e.shiftKey) { store.moveTo(item, state.t + direction * span, { push: true }); return }
            if (e.altKey) { store.moveTo(item, state.t + direction / store.pps(item), { push: true }); return }
            if (isTrackpad(e)) {
                const delta = Math.abs(e.deltaX) > Math.abs(e.deltaY) ? e.deltaX : e.deltaY
                store.moveTo(item, state.t + delta / store.pps(item), { push: true })
                return
            }
            const now = performance.now()
            const [at, mul] = accelerated(wheelAt, wheelMul, now)
            wheelAt = at; wheelMul = mul
            store.moveTo(item, state.t + direction * 0.10 * span * mul, { push: true })
        }

        // ------------------------------------------------------------ strip gestures
        function stripBox(item) {
            const el = strips.get(item.id)
            return el ? el.getBoundingClientRect() : null
        }

        /**
         * Press and drag place the indicator absolutely: the frame under the pointer is the
         * frame the preview shows. Held inside the edge margin, the loop below keeps moving
         * the indicator instead, so a long recording can be swept without a wrist.
         */
        function beginDrag(item, e) {
            if (e.button !== 0) return
            const el = strips.get(item.id)
            const box = stripBox(item)
            if (!el || !box) return
            e.preventDefault()
            store.activate(item.id)
            if (el.setPointerCapture) { try { el.setPointerCapture(e.pointerId) } catch (err) { /* ignore */ } }
            pointerPosition = e.clientX
            dragState = { item, pointerId: e.pointerId, box }
            store.moveTo(item, store.timeAt(item, e.clientX - box.left))
            startDragLoop()
        }

        function onDragMove(e) {
            if (!dragState || e.pointerId !== dragState.pointerId) return
            pointerPosition = e.clientX
            const margin = Math.max(EDGE_FRACTION * dragState.box.width, EDGE_MIN_PX)
            const inMargin = pointerPosition < dragState.box.left + margin ||
                pointerPosition > dragState.box.right - margin
            // In the margin the rAF loop owns the time; anywhere else the pointer does.
            if (!inMargin) {
                store.moveTo(dragState.item, store.timeAt(dragState.item, pointerPosition - dragState.box.left))
            }
        }

        function endDrag() {
            dragState = null
            pointerPosition = 0
            if (rafId) { cancelAnimationFrame(rafId); rafId = 0 }
        }

        function startDragLoop() {
            if (rafId) return
            const tick = () => {
                if (!dragState) { rafId = 0; return }
                const { item, box } = dragState
                const margin = Math.max(EDGE_FRACTION * box.width, EDGE_MIN_PX)
                let speed = 0
                if (pointerPosition < box.left + margin) speed = -(box.left + margin - pointerPosition) / margin
                else if (pointerPosition > box.right - margin) speed = (pointerPosition - (box.right - margin)) / margin
                if (speed) {
                    const state = store.row(item.id)
                    // Held against the edge: relative movement, so the strip follows.
                    store.moveTo(item, state.t + speed * 0.9 * store.windowSeconds(item) / 60, { push: true })
                }
                rafId = requestAnimationFrame(tick)
            }
            rafId = requestAnimationFrame(tick)
        }

        /** The position bar: one drag puts the indicator anywhere in the recording. */
        function beginBarDrag(item, e) {
            const box = e.currentTarget.getBoundingClientRect()
            const place = ev => {
                const fraction = Math.min(1, Math.max(0, (ev.clientX - box.left) / box.width))
                store.activate(item.id)
                // The *effective* duration, not the name's: a row whose name carries no length
                // has a probed one, and `item.durationSeconds` is 0 there — which pinned the
                // indicator to the very start on every bar click.
                store.moveTo(item, fraction * store.durationOf(item))
            }
            place(e)
            const move = ev => place(ev)
            const up = () => {
                window.removeEventListener('pointermove', move)
                window.removeEventListener('pointerup', up)
            }
            window.addEventListener('pointermove', move)
            window.addEventListener('pointerup', up)
        }

        function onDblclickHead(item) { store.resetZoom(item) }

        /** Density is a frames-per-screen choice, so the buttons are the whole control. */
        function setDensity(px) { store.setDensity(px) }

        /** A frame arrived: show it (again) and tell the store this timestamp is real. */
        function onFrameLoad(item, t, e) {
            e.target.style.visibility = ''
            store.noteFramePainted(item, t)
            store.noteFrameSettled(item, t, true)
        }

        /**
         * A frame that cannot be extracted leaves the cell's own background, which reads as
         * "no frame" rather than a broken-image glyph — and tells the store where the content
         * seems to end, because these recordings' containers claim a length their frames do
         * not have (see `durationOf`).
         */
        function onFrameError(item, t, e) {
            e.target.style.visibility = 'hidden'
            store.noteFrameFailed(item, t)
            store.noteFrameSettled(item, t, false)
        }

        // ------------------------------------------------------------ observations
        function registerStrip(id, el) {
            if (!el) { strips.delete(id); return }
            strips.set(id, el)
            store.setRowWidth(id, el.clientWidth)
            if (stripObserver) stripObserver.observe(el)
        }

        function registerRow(id, el) {
            if (!el) { observed.delete(id); return }
            observed.set(id, el)
            if (rowObserver) rowObserver.observe(el)
        }

        // ------------------------------------------------------------ playback
        function destroyPlayer() {
            if (hls) { try { hls.destroy() } catch (e) { /* already gone */ } hls = null }
            const el = previewEl.value
            if (el) { try { el.pause() } catch (e) { /* not playing */ } el.removeAttribute('src') }
        }

        /**
         * Space plays the active row from the indicator.
         *
         * The still frame and the video are two ways to fill the same panel: while playing,
         * the video owns the pixels and the still image is dropped, so the two never fight
         * over the picture.
         */
        async function startPlayback(item, at) {
            destroyPlayer()
            await nextTick()
            const el = previewEl.value
            if (!el) return
            const url = `/api/media/${item.id}/preview.m3u8?q=low`
            if (window.Hls && window.Hls.isSupported()) {
                hls = new window.Hls({ lowLatencyMode: false, maxBufferLength: 20 })
                hls.loadSource(url)
                hls.attachMedia(el)
                hls.on(window.Hls.Events.MANIFEST_PARSED, () => { el.currentTime = at; el.play().catch(() => {}) })
            } else {
                el.src = url
                el.currentTime = at
                el.play().catch(() => {})
            }
        }

        function onPlayhead() {
            const item = activeItem.value
            const el = previewEl.value
            if (!item || !el || !store.playing.value) return
            store.playhead.value = el.currentTime
            // The row's indicator follows playback, and the strip follows the indicator.
            store.moveTo(item, el.currentTime, { push: true })
        }

        watch(() => store.playing.value, (on) => {
            const item = activeItem.value
            if (on && item) startPlayback(item, store.row(item.id).t)
            else destroyPlayer()
        })

        watch(() => store.activeId.value, () => {
            // Playback belongs to one recording: switching rows stops the stream rather
            // than letting a detached player keep transcoding on the host.
            if (store.playing.value) store.playing.value = false
        })

        // ------------------------------------------------------------ filters
        /**
         * Filter changes reload from page 1, debounced: one page is a screenful of
         * recordings and each row immediately starts extracting thumbnails, so firing on
         * every keystroke would queue work for a query the user is still typing.
         */
        watch([lib.q, lib.sort, lib.roomFilter, lib.eventsOnly], () => {
            clearTimeout(filterTimer)
            filterTimer = setTimeout(() => { lib.reloadLibrary(); store.persistFilters() }, 250)
        })

        function onSearchInput() {
            clearTimeout(filterTimer)
            filterTimer = setTimeout(() => { lib.q.value = searchDraft.value }, 250)
        }

        /**
         * The date input narrows through the search box rather than a new endpoint: a
         * recording's file name carries `YYYY-MM-DD-HHMMSS`, and `q` is a file-name
         * substring match, so the filter covers the whole library server-side.
         */
        function onDateChange() {
            const stripped = searchDraft.value.replace(/\d{4}-\d{2}-\d{2}/g, '').trim()
            searchDraft.value = (dateFilter.value ? dateFilter.value + ' ' + stripped : stripped).trim()
            lib.q.value = searchDraft.value
            store.persistFilters()
        }

        // ------------------------------------------------------------ deletion
        async function deleteChecked() {
            await store.deleteChecked()
            if (!items.value.some(it => it.id === store.activeId.value)) {
                store.activate(items.value.length ? items.value[0].id : '')
            }
            store.persistFilters()
        }

        function openInEditor(item) { location.href = '/?id=' + encodeURIComponent(item.id) }

        // ------------------------------------------------------------ keyboard
        function isTyping(target) {
            return !!target && (target.isContentEditable ||
                ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName))
        }

        /** The shared accelerator, for held arrow keys as well as the wheel. */
        function keyStep() {
            const now = performance.now()
            const [at, mul] = accelerated(keyAt, keyMul, now)
            keyAt = at; keyMul = mul
            return mul
        }

        function onKeyDown(e) {
            if (isTyping(e.target)) return
            const list = items.value
            if (!list.length) return
            const item = activeItem.value || list[0]
            switch (e.key) {
                case 'ArrowDown':
                case 'ArrowUp': {
                    e.preventDefault()
                    const moved = store.moveActive(e.key === 'ArrowDown' ? 1 : -1)
                    if (moved) store.activate(moved.id)
                    return
                }
                case 'ArrowLeft':
                case 'ArrowRight': {
                    e.preventDefault()
                    if (!item) return
                    const dir = e.key === 'ArrowRight' ? 1 : -1
                    store.moveTo(item, store.row(item.id).t + dir * keyStep(), { push: true })
                    return
                }
                case ' ': {
                    e.preventDefault()
                    if (!store.activeId.value) store.activate(item.id)
                    store.togglePlay()
                    return
                }
                case 'x':
                case 'X': {
                    e.preventDefault()
                    const index = list.findIndex(it => it.id === item.id)
                    if (e.shiftKey) lib.selectRange(index)
                    else lib.toggleSelected(item.id)
                    return
                }
                case 'Delete': {
                    e.preventDefault()
                    // Nothing ticked means nothing deleted: this is a reflex key, and an
                    // accidental press must not remove the row under the cursor.
                    if (lib.checked.value.size) deleteChecked()
                    return
                }
                case 'Escape': {
                    if (store.playing.value) { e.preventDefault(); store.playing.value = false }
                    return
                }
                case 'a':
                case 'A': {
                    if (!(e.ctrlKey || e.metaKey)) return
                    e.preventDefault()
                    lib.toggleCheckAll()
                    return
                }
                default:
            }
        }

        function onWindowHide() { if (document.hidden) store.playing.value = false }

        // ------------------------------------------------------------ lifecycle
        onMounted(async () => {
            const found = /(\d{4}-\d{2}-\d{2})/.exec(searchDraft.value)
            if (found) dateFilter.value = found[1]

            stripObserver = new ResizeObserver(entries => {
                for (const entry of entries) {
                    const id = entry.target.dataset.mediaId
                    if (id) store.setRowWidth(id, entry.target.clientWidth)
                }
            })
            rowObserver = new IntersectionObserver(entries => {
                for (const entry of entries) {
                    const id = entry.target.dataset.mediaId
                    if (!id) continue
                    store.setVisible(id, entry.isIntersecting)
                    if (!entry.isIntersecting) continue
                    const item = items.value.find(it => it.id === id)
                    if (!item) continue
                    // Only rows on screen may extract frames: a page is already the server's
                    // worst case, and rows below the fold would queue seeks nobody sees.
                    store.setRowWidth(id, entry.target.clientWidth)
                    // A row whose name carries no clip length needs one measurement before it
                    // can draw anything; doing it on visibility beats waiting for a hover,
                    // and the store debounces and caches it.
                    store.probeDuration(item)
                    store.prewarm(item)
                }
            }, { root: rowsEl.value, rootMargin: '300px 0px' })

            window.addEventListener('keydown', onKeyDown, true)
            window.addEventListener('pointermove', onDragMove)
            window.addEventListener('pointerup', endDrag)
            window.addEventListener('pointercancel', endDrag)
            document.addEventListener('visibilitychange', onWindowHide)

            await lib.loadConfig()
            await store.bind()
            await nextTick()
            for (const [id, el] of observed) rowObserver.observe(el)
            for (const [id, el] of strips) { stripObserver.observe(el); store.setRowWidth(id, el.clientWidth) }
            if (items.value.length) store.activate(items.value[0].id)
        })

        onUnmounted(() => {
            window.removeEventListener('keydown', onKeyDown, true)
            window.removeEventListener('pointermove', onDragMove)
            window.removeEventListener('pointerup', endDrag)
            window.removeEventListener('pointercancel', endDrag)
            document.removeEventListener('visibilitychange', onWindowHide)
            if (stripObserver) stripObserver.disconnect()
            if (rowObserver) rowObserver.disconnect()
            if (rafId) cancelAnimationFrame(rafId)
            destroyPlayer()
        })

        return {
            lib, store, items, visibleRows, DENSITIES, rowHeight,
            dateFilter, searchDraft, activeItem, checkedList, checkedBytes, failureText,
            previewEl, rowsEl, previewTarget, previewShown, previewTime,
            tc, fmtDur, fmtSize,
            onWheel, beginDrag, beginBarDrag, onDblclickHead, onFrameError, onFrameLoad, setDensity, registerStrip, registerRow,
            onSearchInput, onDateChange, deleteChecked, openInEditor, onPlayhead,
            pctOf, stripCells, rowOf, offsetOfRow, indicatorOf
        }
    },

    template: `
    <header class="flex items-center gap-3 px-4 py-2 border-b border-gray-800 bg-[#12151a] shrink-0">
        <div class="font-semibold tracking-wide text-lg">XhCut</div>
        <div class="text-xs text-gray-500 mono">{{ lib.health.value ? lib.health.value.version : '...' }}</div>
        <div v-if="lib.health.value" class="text-xs text-gray-400">
            <span class="text-gray-500">indexed</span> {{ lib.health.value.indexed }}
            <span v-if="lib.health.value.lastScanMillis" class="text-gray-600 mono">{{ (lib.health.value.lastScanMillis/1000).toFixed(1) }}s</span>
        </div>
        <span class="text-xs text-rose-300 border border-rose-900 rounded px-2 py-0.5">快速删除</span>
        <div class="flex-1"></div>
        <!-- Discrete steps rather than a range input on purpose: Chrome lets a wheel
             scroll change a focused range, so scrolling the page with the pointer over the
             slider silently re-densified every row, and session restore could also put the
             handle back somewhere the store never chose. Buttons have neither problem. -->
        <div class="flex items-center gap-1 text-xs text-gray-400">
            <span>缩略图密度</span>
            <button v-for="px in DENSITIES" :key="px" @click="setDensity(px)"
                    class="px-1.5 py-0.5 rounded border"
                    :class="store.density.value === px ? 'border-sky-600 bg-sky-900/40 text-sky-200' : 'border-gray-700 hover:bg-gray-800'">
                {{ px }}
            </button>
        </div>
        <a href="/" class="text-xs px-3 py-1 rounded border border-gray-700 hover:bg-gray-800">返回编辑</a>
    </header>

    <div v-if="!lib.deleteEnabled.value" role="status" class="px-3 py-1 text-xs text-amber-300">
        媒体根只读（{{ lib.deleteBlockedReason.value || '写探测失败' }}）：删除控件已禁用。
    </div>
    <div v-else-if="store.notice.value" role="status" class="px-3 py-1 text-xs text-sky-300">{{ store.notice.value }}</div>

    <div class="flex flex-1 min-h-0 overflow-hidden">
        <!-- ============================== left rail ============================== -->
        <aside class="shrink-0 w-[380px] border-r border-gray-800 flex flex-col min-h-0">
            <div class="bg-black relative" style="height: 214px">
                <video v-show="store.playing.value" ref="previewEl" class="w-full h-full" playsinline muted
                       @timeupdate="onPlayhead"></video>
                <img v-if="!store.playing.value && previewShown" :src="previewShown" alt=""
                     class="absolute inset-0 w-full h-full" style="object-fit: contain" />
                <div v-else-if="!store.playing.value" class="absolute inset-0 flex items-center justify-center text-xs text-gray-600">
                    {{ activeItem ? '加载预览…' : '把指针移到某一行上' }}
                </div>
                <!-- The panel keeps the last frame that loaded while the next one is on its way:
                     a frame can take a second on a long recording, and a blank panel reads as a
                     broken preview. The hint says which of the two is on screen. -->
                <div v-if="!store.playing.value && previewShown && previewShown !== previewTarget"
                     class="absolute bottom-1 right-1 px-1.5 py-0.5 rounded bg-black/60 text-[10px] text-gray-300">
                    取帧中…
                </div>
                <div class="absolute top-2 left-2 text-[11px] mono px-2 py-0.5 rounded bg-black/70 text-gray-200">
                    {{ tc(previewTime) }}
                </div>
                <div v-if="store.playing.value" class="absolute top-2 right-2 text-[10px] px-1.5 py-0.5 rounded bg-sky-900/80 text-sky-200">
                    播放中（空格暂停）
                </div>
            </div>

            <div v-if="activeItem" class="px-3 py-2 border-b border-gray-800">
                <div class="text-[13px] truncate" :title="activeItem.relPath">{{ activeItem.fileName }}</div>
                <div class="flex items-center gap-3 mt-1 text-[11px] text-gray-500 mono">
                    <span>{{ visibleRows.indexOf(activeItem) + 1 }} / {{ visibleRows.length }}</span>
                    <span>{{ fmtDur(activeItem.durationSeconds) }}</span>
                    <span>{{ fmtSize(activeItem.sizeBytes) }}</span>
                    <span class="truncate">{{ activeItem.room }}</span>
                    <span class="flex-1"></span>
                    <button class="tbtn" @click="openInEditor(activeItem)">在编辑器中打开</button>
                </div>
            </div>

            <div class="p-3 space-y-2 border-b border-gray-800">
                <input v-model="searchDraft" @input="onSearchInput" autocomplete="off" placeholder="搜索文件 / 房间…"
                       class="w-full bg-[#0f1216] border border-gray-700 rounded px-3 py-1.5 text-sm outline-none focus:border-sky-600" />
                <div class="flex gap-2">
                    <select v-model="lib.sort.value"
                            class="flex-1 bg-[#0f1216] border border-gray-700 rounded px-2 py-1 text-xs">
                        <option value="heat">按玩具热度</option>
                        <option value="date">按时间</option>
                        <option value="size">按大小</option>
                        <option value="duration">按时长</option>
                        <option value="room">按房间</option>
                        <option value="name">按文件名</option>
                    </select>
                    <select v-model="lib.roomFilter.value"
                            class="flex-1 bg-[#0f1216] border border-gray-700 rounded px-2 py-1 text-xs">
                        <option value="">全部房间</option>
                        <option v-for="r in lib.rooms.value" :key="r.room" :value="r.room">{{ r.room }} ({{ r.count }})</option>
                    </select>
                </div>
                <div class="flex items-center gap-3 text-xs text-gray-400">
                    <input type="date" v-model="dateFilter" @change="onDateChange" autocomplete="off"
                           class="bg-[#0f1216] border border-gray-700 rounded px-2 py-1 text-xs" />
                    <label class="flex items-center gap-1.5 select-none">
                        <input type="checkbox" v-model="lib.eventsOnly.value" autocomplete="off" class="accent-sky-600" />
                        有 .event
                    </label>
                    <label class="flex items-center gap-1.5 select-none">
                        <input type="checkbox" v-model="lib.onlyChecked.value" autocomplete="off" class="accent-sky-600" />
                        仅已选中
                    </label>
                </div>
                <div class="flex items-center gap-2 text-xs">
                    <label class="flex items-center gap-1.5 text-gray-400 select-none">
                        <input type="checkbox" class="accent-sky-600"
                               :checked="lib.checked.value.size === items.length && items.length > 0"
                               @change="lib.toggleCheckAll()" />
                        全选已加载
                    </label>
                    <span class="mono text-gray-500">{{ items.length }}/{{ lib.total.value }}</span>
                    <span class="flex-1"></span>
                    <span class="text-gray-600">Shift 连选 · Ctrl 点选</span>
                </div>
            </div>

            <!-- ======================== pending-delete panel ======================== -->
            <div class="flex-1 min-h-0 flex flex-col">
                <div class="px-3 py-2 border-b border-gray-800 flex items-center gap-2 text-xs">
                    <span class="text-rose-300">待删</span>
                    <span class="mono text-gray-400">{{ checkedList.length }} 条 · {{ fmtSize(checkedBytes) }}</span>
                    <span class="flex-1"></span>
                    <button v-if="checkedList.length" class="tbtn" @click="lib.clearChecked()">清空</button>
                </div>
                <div class="flex-1 overflow-y-auto scroll">
                    <div v-if="!checkedList.length" class="p-3 text-xs text-gray-500">
                        还没有选中。点行右侧复选框，或在活动行上按 X 标记。
                    </div>
                    <div v-for="it in checkedList" :key="it.id" class="px-3 py-1.5 border-b border-gray-900">
                        <div class="flex items-center gap-2">
                            <span class="text-[12px] truncate flex-1" :title="it.relPath">{{ it.fileName }}</span>
                            <button class="text-[11px] text-gray-500 hover:text-gray-300"
                                    title="从待删列表移除" @click="lib.toggleSelected(it.id)">✕</button>
                        </div>
                        <div class="text-[10px] text-gray-500 mono">{{ fmtSize(it.sizeBytes) }} · {{ fmtDur(it.durationSeconds) }}</div>
                    </div>
                </div>
                <div class="p-3 border-t border-gray-800 space-y-2">
                    <div v-if="store.progress.value" class="text-xs text-sky-300 mono">
                        删除中 {{ store.progress.value.done }}/{{ store.progress.value.total }}…
                    </div>
                    <div v-if="store.deleteFailures.value.length"
                         class="max-h-24 overflow-y-auto scroll text-[11px] text-rose-300 whitespace-pre-wrap mono border border-rose-900/60 rounded p-2">{{ failureText }}</div>
                    <button class="w-full text-xs px-3 py-2 rounded border"
                            :class="lib.checked.value.size && !lib.deleting.value
                                ? 'bg-rose-950/60 border-rose-800 text-rose-200 hover:bg-rose-900/60'
                                : 'border-gray-800 text-gray-600'"
                            :disabled="!lib.checked.value.size || lib.deleting.value"
                            @click="deleteChecked">
                        {{ lib.deleting.value ? '删除中…' : ('删除 ' + checkedList.length + ' 条（无需确认）') }}
                    </button>
                    <div class="text-[10px] text-gray-500">
                        源文件、同名 .event 与全部缓存一起删除，不可恢复。串行执行，失败项保留并显示原因。
                    </div>
                </div>
            </div>
        </aside>

        <!-- ================================ rows ================================ -->
        <main ref="rowsEl" class="flex-1 min-w-0 overflow-y-auto scroll" @scroll.passive="lib.onLibraryScroll($event)">
            <div v-if="lib.loading.value && !items.length" class="p-4 text-sm text-gray-500">加载中…</div>
            <div v-else-if="!visibleRows.length" class="p-4 text-sm text-gray-500">没有索引到录像。</div>

            <div v-for="(it, idx) in visibleRows" :key="it.id" :data-media-id="it.id"
                 :ref="el => registerRow(it.id, el)"
                 class="flex items-stretch border-b border-gray-900"
                 :class="store.activeId.value === it.id ? 'bg-[#141a22]' : (lib.checked.value.has(it.id) ? 'bg-sky-950/20' : '')"
                 @pointerenter="store.activate(it.id)">

                <!-- row head: identity and this row's own zoom -->
                <div class="shrink-0 w-[190px] px-2 py-1.5 border-r border-gray-900" @dblclick="onDblclickHead(it)">
                    <div class="flex items-center gap-1.5">
                        <span class="text-[10px] mono text-gray-600 w-6">{{ idx + 1 }}</span>
                        <span class="text-[12px] truncate flex-1" :title="it.relPath">{{ it.fileName }}</span>
                    </div>
                    <div class="flex items-center gap-2 mt-1 text-[10px] text-gray-500 mono">
                        <span>{{ store.durationOf(it) > 0 ? fmtDur(store.durationOf(it)) : (it.sizeBytes === 0 ? '空文件' : '损坏') }}</span>
                        <span>{{ fmtSize(it.sizeBytes) }}</span>
                        <span v-if="it.hasEvents" class="px-1 py-px rounded bg-sky-900/70 text-sky-300">event</span>
                    </div>
                    <div class="flex items-center gap-1 mt-1 text-[10px]">
                        <button class="px-1.5 rounded border border-gray-700 hover:bg-gray-800"
                                title="缩小（Ctrl+滚轮也可）" @click.stop="store.zoomBy(it, 1/1.5)">−</button>
                        <button class="px-1.5 rounded border border-gray-700 hover:bg-gray-800"
                                title="适应整条（双击行头）" @click.stop="store.resetZoom(it)">fit</button>
                        <button class="px-1.5 rounded border border-gray-700 hover:bg-gray-800"
                                title="放大（Ctrl+滚轮也可）" @click.stop="store.zoomBy(it, 1.5)">＋</button>
                        <span class="mono text-gray-500">{{ rowOf(it).zoom.toFixed(2) }}×</span>
                        <span class="flex-1"></span>
                        <button class="px-1.5 rounded border border-gray-700 hover:bg-gray-800"
                                title="在编辑器中打开" @click.stop="openInEditor(it)">编辑</button>
                    </div>
                </div>

                <!-- filmstrip: the indicator owns the position, the strip follows at the edge -->
                <div class="flex-1 min-w-0 relative">
                    <div :ref="el => registerStrip(it.id, el)" :data-media-id="it.id" data-strip="1"
                         class="relative overflow-hidden select-none cursor-ew-resize"
                         :style="{ height: rowHeight + 'px', background: '#0d1014' }"
                         @pointerdown="beginDrag(it, $event)"
                         @wheel="onWheel(it, $event)">
                        <!-- A recording the index knows nothing about (a 0-byte name, a stale row)
                             has no timeline to draw; saying so beats an empty black band. -->
                        <!-- Broken recordings are exactly what this page exists to find: the
                             library holds 0-byte and truncated placeholder files that cannot be
                             decoded, so say which it is instead of an empty black band. -->
                        <div v-if="store.durationOf(it) <= 0"
                             class="absolute inset-0 flex items-center gap-2 text-[11px] px-3"
                             :class="it.sizeBytes === 0 ? 'text-rose-400/80' : 'text-amber-400/80'">
                            <span>{{ it.sizeBytes === 0 ? '空文件（0 字节）——无法生成时间轴' : '无法解码（文件损坏或被截断）' }}</span>
                            <span class="text-gray-500">仍可勾选删除</span>
                        </div>
                        <div v-for="t in stripCells(it)" :key="t"
                             class="absolute top-0 bottom-[5px] overflow-hidden border-r border-gray-800"
                             :style="{ left: offsetOfRow(it, t) + 'px', width: store.density.value + 'px', background: '#17202b' }">
                            <!-- Images are only requested for the row the queue has released
                                 (see showFrames): one row at a time keeps the host's four
                                 extraction permits on the row being read instead of spreading
                                 them across twenty, so the top of the list is usable at once. -->
                            <img v-if="store.showFrames(it.id)" :src="store.frameUrl(it, t)"
                                 decoding="async" draggable="false"
                                 class="absolute inset-0 w-full h-full" style="object-fit: cover"
                                 @load="onFrameLoad(it, t, $event)" @error="onFrameError(it, t, $event)" />
                            <span class="absolute bottom-0 left-0 px-1 bg-black/60 text-[9px] mono text-gray-300">{{ fmtDur(t) }}</span>
                        </div>
                        <div class="absolute top-0 bottom-0 w-px bg-rose-500 z-20 pointer-events-none"
                             :style="{ left: indicatorOf(it) + 'px' }">
                            <div class="absolute -top-0.5 -left-[5px] w-[11px] h-[10px] bg-rose-500"
                                 style="clip-path: polygon(0 0, 100% 0, 50% 100%)"></div>
                        </div>
                        <div class="absolute bottom-0 left-0 right-0 h-[5px] bg-[#151a20] cursor-pointer"
                             @pointerdown.stop="beginBarDrag(it, $event)">
                            <div class="absolute top-0 bottom-0 w-1.5 bg-rose-500/80 rounded-sm"
                                 :style="{ left: 'calc(' + pctOf(it) + '% - 3px)' }"></div>
                        </div>
                    </div>
                </div>

                <!-- the tick that marks this recording for deletion -->
                <label class="shrink-0 w-[46px] flex items-center justify-center border-l border-gray-900 cursor-pointer"
                       :class="lib.checked.value.has(it.id) ? 'bg-rose-950/40' : ''">
                    <input type="checkbox" class="accent-rose-600 w-4 h-4"
                           :checked="lib.checked.value.has(it.id)"
                           @click.stop="lib.toggleCheckedId(it.id, $event)" />
                </label>
            </div>

            <div v-if="items.length" class="p-3 text-center text-xs text-gray-500">
                <span v-if="lib.libraryLoadingMore.value">加载中…</span>
                <button v-else-if="!lib.libraryDone.value" class="tbtn" @click="lib.loadLibrary(true)">
                    加载更多（{{ items.length }} / {{ lib.total.value }}）
                </button>
                <span v-else class="text-gray-600">已显示全部 {{ lib.total.value }} 条</span>
            </div>
        </main>
    </div>
    `
}
