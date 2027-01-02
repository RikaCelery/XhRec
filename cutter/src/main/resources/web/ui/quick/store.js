// Quick-delete view: geometry, per-row indicator state, and the batch-delete run.
//
// The view is a list of recordings, one filmstrip per row. Every row owns exactly one
// position — the indicator's time `t` — and no gesture ever pans the strip directly:
//
//   * a click or drag on the strip *sets* `t` (absolute), so the picture under the
//     indicator is the picture the pointer asked for;
//   * the wheel and a trackpad nudge `t` relatively (one mouse notch is 10% of the window,
//     a trackpad gesture is proportional to its own pixel delta);
//   * the strip itself only scrolls when the indicator reaches the edge margin — the
//     "edge push" — so the background stays still while the user works inside the window.
//
// That is why `t` and `windowStart` are the whole model: everything else (which cells are
// on screen, where the indicator is drawn) is derived.
import { ref } from 'vue'
import { libraryStore, QUICK_PAGE } from '../library.js'

/** Thumbnail widths a user can pick from. Bigger = fewer, larger frames per screen. */
export const DENSITIES = [48, 64, 96, 144, 192, 256]
/**
 * Frame widths asked of `/frame`, coarser than the density slider on purpose.
 *
 * The server keys every cached frame by width, so a continuous width would mean a full
 * re-extraction every time the slider moved. Rounding up to one of five buckets keeps the
 * neighbouring density steps on the same cache entries.
 */
const WIDTH_BUCKETS = [128, 192, 288, 384, 512]
/** Frame extraction permission is tied to pixels actually painted. */
const PREVIEW_WIDTH = 640
/** The server's frame cache grid: every level of the ladder is a multiple of this. */
const FRAME_BUCKET_SECONDS = 0.1
/** Edge margin: the strip starts following once the indicator is this close to the side. */
export const EDGE_FRACTION = 0.15
export const EDGE_MIN_PX = 48
const STORAGE_KEY = 'xhcut:quick:v1'

const lib = libraryStore()

function readStored() {
    try {
        const saved = JSON.parse(localStorage.getItem(STORAGE_KEY) || '{}')
        return {
            thumbW: DENSITIES.includes(saved.thumbW) ? saved.thumbW : 96,
            // The quick view's filters are stored separately from the editor's draft: the
            // editor's snapshot also carries `edited`, and writing it from here could clear
            // its unsaved-changes warning.
            q: typeof saved.q === 'string' ? saved.q : '',
            sort: ['heat', 'date', 'size', 'duration', 'room', 'name'].includes(saved.sort) ? saved.sort : 'heat',
            roomFilter: typeof saved.roomFilter === 'string' ? saved.roomFilter : '',
            eventsOnly: saved.eventsOnly !== false
        }
    } catch (e) {
        return { thumbW: 96, q: '', sort: 'heat', roomFilter: '', eventsOnly: true }
    }
}

export function createQuickStore() {
    const saved = readStored()

    /** Frame width per row, in CSS pixels. */
    const density = ref(saved.thumbW)
    /** Ids whose strip is currently in the viewport (only those may fetch frames). */
    const visible = ref(new Set())
    /** The row the preview, keyboard and Space follow. */
    const activeId = ref('')
    /**
     * Per recording: { t, start, zoom }.
     *
     * `start` is the left edge of the strip's window in seconds and `zoom` is relative to
     * "the whole recording fits the row" (zoom 1). Kept per id so moving between rows does
     * not lose the place the user was studying.
     */
    const rows = ref({})
    /** Measured strip width per row, from a ResizeObserver. */
    const widths = ref({})

    /**
     * Durations measured by ffprobe, by id — used only when the file name carries none.
     *
     * The name's number is the *clip* length, and it is the trustworthy one for these
     * recordings. The container's duration is the **session** timeline: `...-2026-08-22-004257-2m2s.mp4`
     * reports 2924 s (48 min) with its video packets at 2804–2924 s, while seeking is
     * normalised to the clip so frames exist for `[0, clipLength)`. A timeline built from the
     * container would be 97% holes — that is exactly the bug where thumbnails vanished as the
     * row measured itself.
     */
    const durations = ref({})
    const probed = new Set()
    const probeTimers = new Map()

    /**
     * What the strip has learned about a row's extractable range, by id.
     *
     * Rows whose name carries no length (`-init` segments) have nothing better than the
     * container's session duration, which is far too long. The frames themselves are the
     * authority: the highest timestamp that painted, and the lowest that failed. The latter
     * cuts the timeline at the real end of the content; a later paint above it means the
     * failure was transient, so it is lifted again.
     */
    const paintedEnd = ref({})
    const failedFrom = ref({})

    const playing = ref(false)
    const playhead = ref(0)
    const notice = ref('')
    /** { done, total } while a no-confirm delete is running. */
    const progress = ref(null)
    const deleteFailures = ref([])

    /** Writes this view's knobs and filters to `localStorage`. */
    function persistFilters() {
        try {
            localStorage.setItem(STORAGE_KEY, JSON.stringify({
                thumbW: density.value,
                q: lib.q.value, sort: lib.sort.value,
                roomFilter: lib.roomFilter.value, eventsOnly: lib.eventsOnly.value
            }))
        } catch (e) { /* private mode: persistence is a convenience, not a requirement */ }
    }

    function row(id) {
        let state = rows.value[id]
        if (!state) {
            state = { t: 0, start: 0, zoom: 1 }
            rows.value = { ...rows.value, [id]: state }
        }
        return state
    }

    /**
     * The timeline length for a row: the clip length from the name first, the probed duration
     * as a fallback, and always capped by what the strip has actually seen paint.
     */
    function durationOf(item) {
        const named = item.durationSeconds > 0 ? item.durationSeconds : 0
        // The name's clip length is the authority: it is what the recorder wrote, and it is
        // right even when the container's own duration is the session timeline. Only a row
        // whose name carries no length has to be measured, and only those can be trimmed by
        // what the frames say.
        if (named > 0) return named
        const measured = durations.value[item.id] > 0 ? durations.value[item.id] : 0
        const floor = failedFrom.value[item.id]
        const painted = paintedEnd.value[item.id] || 0
        // A failure at a timestamp *below* one that painted is noise — a transient 500 during a
        // scan, a busy host — not the end of the content. Treating it as the end collapsed a
        // whole row's timeline to a few seconds, and then every click pinned the indicator
        // there. Only cut where nothing beyond the failure has ever painted.
        if (floor != null && floor > 0 && floor > painted) {
            return measured > 0 ? Math.min(measured, floor) : floor
        }
        return measured
    }

    /** Re-clamps every row's indicator after a duration changed under it. */
    function reflowRows() {
        const next = {}
        let changed = false
        for (const [id, state] of Object.entries(rows.value)) {
            const item = lib.items.value.find(it => it.id === id)
            if (!item) { next[id] = state; continue }
            const duration = durationOf(item)
            const clamped = duration > 0 ? Math.min(state.t, duration) : 0
            if (clamped !== state.t) {
                changed = true
                next[id] = { ...state, t: clamped, start: 0 }
            } else {
                next[id] = state
            }
        }
        if (changed) rows.value = next
    }

    /** A cell painted at [t]: remember it, and lift a failure floor it disproves. */
    function noteFramePainted(item, t) {
        if (!(paintedEnd.value[item.id] >= t)) {
            paintedEnd.value = { ...paintedEnd.value, [item.id]: t }
        }
        const floor = failedFrom.value[item.id]
        if (floor != null && t >= floor) {
            const next = { ...failedFrom.value }
            delete next[item.id]
            failedFrom.value = next
        }
    }

    /** A cell failed: the content may simply end here, so record the first such time. */
    function noteFrameFailed(item, t) {
        // Rejected at the source rather than at read time: a failure below something that
        // already painted is noise, and storing it would *lower* a genuine boundary (45 s
        // overwriting 115 s) and quietly re-lengthen the timeline it had already trimmed.
        const painted = paintedEnd.value[item.id] || 0
        if (t <= painted) return
        const floor = failedFrom.value[item.id]
        if (floor == null || t < floor) {
            failedFrom.value = { ...failedFrom.value, [item.id]: t }
            reflowRows()
        }
    }

    /**
     * Asks the server to measure one recording that has no length in its name, once, after the
     * row has been active for a moment — hovering down a long list must not fire a probe per
     * row it passes over, and a name that already carries the clip length needs no probe.
     */
    function probeDuration(item) {
        if (item.durationSeconds > 0) return
        if (probed.has(item.id)) return
        probed.add(item.id)
        clearTimeout(probeTimers.get(item.id))
        probeTimers.set(item.id, setTimeout(async () => {
            probeTimers.delete(item.id)
            try {
                const detail = await (await fetch('/api/media/' + item.id)).json()
                if (detail && detail.durationSeconds > 0) {
                    durations.value = { ...durations.value, [item.id]: detail.durationSeconds }
                    reflowRows()
                }
            } catch (e) { /* keep the name's duration; the row still works */ }
        }, 200))
    }

    function stripWidth(item) {
        return widths.value[item.id] || 900
    }

    /** Pixels per second at the current zoom: zoom 1 shows the whole recording in the row. */
    function pps(item) {
        const seconds = durationOf(item)
        const width = stripWidth(item)
        if (!(seconds > 0)) return 1
        return (width / seconds) * row(item.id).zoom
    }

    function windowSeconds(item) {
        const p = pps(item)
        return p > 0 ? stripWidth(item) / p : 0
    }

    /**
     * The extraction step, snapped up to the frame cache's ladder.
     *
     * `thumbW / pps` is "one thumbnail worth of time"; rounding it up to `0.1 * 2^k` keeps
     * neighbouring zoom levels on the same grid, which is what makes zooming reuse frames
     * instead of re-extracting everything at a slightly different timestamp.
     */
    function stepSeconds(item) {
        const p = pps(item)
        if (!(p > 0)) return 1
        const ideal = Math.max(FRAME_BUCKET_SECONDS, density.value / p)
        // Round to the *nearest* rung rather than always up: rounding up guarantees the
        // spacing is at least one thumbnail wide, which leaves black gaps up to a full cell
        // when the rung is coarse. Overlap is acceptable for this view (the user's call), and
        // the nearest rung keeps the spacing within about ±41% of the density either way.
        return FRAME_BUCKET_SECONDS * Math.pow(2, Math.round(Math.log2(ideal / FRAME_BUCKET_SECONDS)))
    }

    /** The longest a window can be scrolled, i.e. where it may legally start. */
    function clampStart(item, start) {
        const span = windowSeconds(item)
        return Math.min(Math.max(0, durationOf(item) - span), Math.max(0, start))
    }

    /**
     * Where the strip's left edge sits: the stored window, clamped to the recording.
     *
     * This is the *display* window and the base for `timeAt`/`offsetOf`, so it must be a pure
     * function of the stored state — deriving a pushed window here would make the drawn strip
     * disagree with the time a click resolves to.
     */
    function windowStart(item) {
        return clampStart(item, row(item.id).start)
    }

    /**
     * The window after the edge margin has been applied: the strip follows the indicator once
     * it is within [EDGE_FRACTION] (or [EDGE_MIN_PX]) of a side, and the indicator stays in
     * the margin.
     *
     * Only *relative* movement uses this — a wheel notch, an arrow key, playback, or a drag
     * held against the edge. An absolute placement (a click, a drag under the pointer, the
     * position bar) is by definition inside the window already, so pushing there scrolled the
     * strip out from under the click: at 4× zoom, clicking the left 10% parked the indicator
     * at the 15% margin and shifted the window left, so repeated clicks near the start walked
     * the view all the way back to 0.
     */
    function pushedStart(item) {
        const state = row(item.id)
        const span = windowSeconds(item)
        const margin = Math.min(span / 2, Math.max(EDGE_FRACTION * span, EDGE_MIN_PX / pps(item)))
        let start = state.start
        if (state.t - start < margin) start = state.t - margin
        else if (state.t - start > span - margin) start = state.t - (span - margin)
        return clampStart(item, start)
    }

    /** The cells to draw for a row: on the step ladder, covering the visible window. */
    function cells(item) {
        const state = row(item.id)
        const duration = durationOf(item)
        if (!(duration > 0) || !visible.value.has(item.id)) return []
        const step = stepSeconds(item)
        const start = windowStart(item)
        const span = windowSeconds(item)
        const floor = failedFrom.value[item.id]
        const out = []
        // Index arithmetic rather than `t += step`: repeated addition drifts, and a cell that
        // lands at 115.19999999999999 instead of 115.2 slips past a `t >= floor` cut and gets
        // re-rendered (and re-failed) forever. The cell times are `index * step`, rounded.
        const from = Math.floor(start / step)
        const count = Math.ceil(span / step) + 2
        for (let i = 0; i < count; i++) {
            const t = Math.round((from + i) * step * 1000) / 1000
            if (t > duration) break
            // A timestamp already known to produce no frame is not drawn at all: rendering it
            // would leave a permanently empty cell at the end of the content.
            if (floor != null && t >= floor - 1e-6) break
            out.push(t)
        }
        return out
    }

    /** The frame width this row should ask for: the shared bucket at or above its density. */
    function frameWidth(item) {
        const wanted = Math.max(64, Math.round(density.value * (window.devicePixelRatio || 1)))
        return WIDTH_BUCKETS.find(w => w >= wanted) || WIDTH_BUCKETS[WIDTH_BUCKETS.length - 1]
    }

    /** Frame URL. Times snap to the server's bucket so a cell is a cache hit, not a miss. */
    function frameUrl(item, t, { priority = false, width = null } = {}) {
        const snapped = Math.round(t / FRAME_BUCKET_SECONDS) * FRAME_BUCKET_SECONDS
        const w = width || frameWidth(item)
        return `/api/media/${item.id}/frame?t=${snapped.toFixed(1)}&w=${w}${priority ? '&p=1' : ''}`
    }

    function previewUrl(item) {
        return frameUrl(item, row(item.id).t, { priority: true, width: PREVIEW_WIDTH })
    }

    /**
     * Asks the server to prewarm the grid for a row's current window.
     *
     * The image requests that follow would otherwise trickle through the browser's
     * per-origin connection limit; this lets the server sweep at its own concurrency and
     * turns those requests into cache hits. Deduplicated per (row, step, window) so
     * scrubbing does not queue the same sweep repeatedly.
     */
    const prewarmed = new Set()
    function prewarm(item) {
        const grid = cells(item)
        if (grid.length < 2) return
        const step = stepSeconds(item)
        const key = `${item.id}|${step.toFixed(3)}|${grid[0].toFixed(1)}|${grid[grid.length - 1].toFixed(1)}|${frameWidth(item)}`
        if (prewarmed.has(key)) return
        if (prewarmed.size > 400) prewarmed.clear()
        prewarmed.add(key)
        const params = new URLSearchParams({
            t0: String(grid[0]), t1: String(grid[grid.length - 1]),
            step: String(step), w: String(frameWidth(item))
        })
        fetch('/api/media/' + item.id + '/frames?' + params).catch(() => {})
    }

    function setRowWidth(id, width) {
        if (width > 0 && widths.value[id] !== width) widths.value = { ...widths.value, [id]: width }
    }

    function setVisible(id, on) {
        const next = new Set(visible.value)
        if (on) next.add(id); else next.delete(id)
        visible.value = next
        if (on) queueRow(id); else dropRow(id)
    }

    // ------------------------------------------------------- one row at a time
    /**
     * Frames are extracted four at a time on the host, and a page is about two hundred of
     * them (twenty rows of thumbnails). Letting every visible row ask at once shares those
     * four permits across all of them, so no row is complete for half a minute — the row the
     * user is actually reading finishes at the same moment as the twentieth. Releasing one
     * row at a time makes the top of the list readable in about the time one row takes, and
     * the rest arrive in the order they are read.
     *
     * A row is released until every cell has settled (loaded or failed) or [ROW_FILL_MS]
     * passes, so one slow or stalled request cannot hold the queue.
     */
    const ROW_FILL_MS = 8000
    const fillQueue = ref([])
    const fillingRow = ref('')
    const filledRows = ref(new Set())
    const settledCells = new Map()
    const rowTimers = new Map()

    /** Whether a row's images may be requested yet. */
    function showFrames(id) {
        return filledRows.value.has(id) || fillingRow.value === id
    }

    function queueRow(id) {
        if (filledRows.value.has(id) || fillingRow.value === id) return
        if (fillQueue.value.includes(id)) return
        fillQueue.value = [...fillQueue.value, id]
        pump()
    }

    /** A row that scrolled away stops waiting for its turn. */
    function dropRow(id) {
        if (!fillQueue.value.includes(id)) return
        fillQueue.value = fillQueue.value.filter(x => x !== id)
    }

    /** The row under the pointer jumps the queue: it is the one being read. */
    function prioritiseRow(id) {
        if (filledRows.value.has(id) || fillingRow.value === id) return
        if (!fillQueue.value.includes(id)) return
        fillQueue.value = [id, ...fillQueue.value.filter(x => x !== id)]
    }

    function pump() {
        if (fillingRow.value) return
        const next = fillQueue.value[0]
        if (!next) return
        fillQueue.value = fillQueue.value.slice(1)
        fillingRow.value = next
        clearTimeout(rowTimers.get(next))
        rowTimers.set(next, setTimeout(() => finishRow(next), ROW_FILL_MS))
    }

    function finishRow(id) {
        clearTimeout(rowTimers.get(id))
        rowTimers.delete(id)
        const done = new Set(filledRows.value)
        done.add(id)
        filledRows.value = done
        if (fillingRow.value === id) fillingRow.value = ''
        pump()
    }

    /**
     * A cell reported in. The queue advances when the *current* row has nothing pending, so
     * a re-render (a duration probe changing the step) is handled by asking the live cell
     * list rather than a count captured when the row was released.
     */
    function noteFrameSettled(item, t, ok) {
        const tenths = Math.round(t * 10)
        const set = settledCells.get(item.id) || new Set()
        set.add(tenths)
        settledCells.set(item.id, set)
        if (fillingRow.value !== item.id) return
        if (cells(item).some(c => !set.has(Math.round(c * 10)))) return
        finishRow(item.id)
    }

    function activate(id) {
        prioritiseRow(id)
        if (activeId.value === id) return
        activeId.value = id
        const item = lib.items.value.find(it => it.id === id)
        if (item) probeDuration(item)
    }

    /**
     * Moves the indicator, then lets the window follow as little as it can.
     *
     * `windowStart` is derived from `t`, so "the timeline follows" and "the timeline stays
     * put" are not two modes: the strip only moves once `t` is inside the edge margin.
     */
    /**
     * Moves the indicator.
     *
     * `push` decides what happens to the window: true for movement that arrives from the edge
     * of the screen (wheel, keys, playback, a drag held at the edge) so the strip follows;
     * false for absolute placement, where the window must stay exactly where it is.
     */
    function moveTo(item, t, { commit = true, push = false } = {}) {
        const duration = durationOf(item)
        const state = row(item.id)
        state.t = Math.min(duration, Math.max(0, t))
        state.start = push ? pushedStart(item) : clampStart(item, state.start)
        if (commit) playhead.value = state.t
    }

    /** Time at a horizontal offset inside the strip. */
    function timeAt(item, offsetPx) {
        return windowStart(item) + offsetPx / pps(item)
    }

    /** Horizontal offset of a time inside the strip. */
    function offsetOf(item, t) {
        return (t - windowStart(item)) * pps(item)
    }

    /**
     * Zoom around the indicator: the time under it does not move, so the strip grows and
     * shrinks around the picture the user is looking at rather than around the row's edge.
     */
    function zoomBy(item, factor) {
        const state = row(item.id)
        const before = offsetOf(item, state.t)
        const span = windowSeconds(item)
        const anchorFrac = span > 0 ? before / stripWidth(item) : 0
        state.zoom = Math.min(40, Math.max(1, state.zoom * factor))
        // Keep the indicator's screen position: start = t - frac * new span.
        state.start = state.t - anchorFrac * windowSeconds(item)
        state.start = windowStart(item)
    }

    function resetZoom(item) {
        const state = row(item.id)
        state.zoom = 1
        state.start = 0
        state.start = windowStart(item)
    }

    /**
     * Density is a *frame size*, not a time scale: the window shows the same span of
     * recording either way, and only the number of frames inside it changes. So nothing
     * about a row's position has to be recomputed here.
     */
    function setDensity(px) {
        if (!DENSITIES.includes(px)) return
        density.value = px
        persistFilters()
    }

    /**
     * Deletes every ticked recording, without a confirmation step.
     *
     * The library store owns the serial run (and the offset bookkeeping that keeps "load
     * more" honest); this only translates its progress into the view's notice/progress
     * state and stops playback, because a deleted recording must not keep streaming.
     */
    async function deleteChecked() {
        if (!lib.checked.value.size || lib.deleting.value) return { deleted: 0, failures: [], stopped: false }
        stopPlayback()
        notice.value = ''
        deleteFailures.value = []
        progress.value = { done: 0, total: lib.checked.value.size }
        const result = await lib.deleteCheckedNow({
            onProgress: (done, total) => { progress.value = { done, total } }
        })
        progress.value = null
        deleteFailures.value = result.failures
        if (result.stopped) {
            notice.value = '媒体根不可写（只读挂载）：已停止后续删除，先修好挂载再继续。'
        } else if (result.failures.length) {
            notice.value = `${result.failures.length} 条删除失败，见下方原因。`
        } else if (result.deleted.size) {
            notice.value = `已删除 ${result.deleted.size} 条。`
        }
        return { deleted: result.deleted.size, failures: result.failures, stopped: result.stopped }
    }

    function stopPlayback() { playing.value = false }

    function togglePlay() {
        if (!activeId.value) return
        playing.value = !playing.value
        if (playing.value) playhead.value = row(activeId.value).t
    }

    /** Runs the cursor over the rows: the keyboard's notion of "the row I mean". */
    function moveActive(step) {
        const list = lib.items.value
        if (!list.length) return null
        const index = list.findIndex(it => it.id === activeId.value)
        const next = Math.min(list.length - 1, Math.max(0, (index < 0 ? 0 : index + step)))
        activate(list[next].id)
        return list[next]
    }

    /**
     * Applies this view's stored filters, points the shared library at the quick view's page
     * size, and loads the first page the rows render.
     */
    async function bind() {
        const stored = readStored()
        lib.q.value = stored.q
        lib.sort.value = stored.sort
        lib.roomFilter.value = stored.roomFilter
        lib.eventsOnly.value = stored.eventsOnly
        lib.pageSize.value = QUICK_PAGE
        await lib.reloadLibrary()
    }

    return {
        lib, density, DENSITIES, visible, activeId, rows,
        playing, playhead, notice, progress, deleteFailures, durations, paintedEnd, failedFrom, PREVIEW_WIDTH,
        row, durationOf, probeDuration, noteFramePainted, noteFrameFailed, pps, windowSeconds, windowStart, stepSeconds, cells, frameWidth, frameUrl, previewUrl,
        prewarm, setRowWidth, setVisible, showFrames, noteFrameSettled, queueRow, prioritiseRow, activate,
        fillingRow, fillQueue, filledRows, moveTo, timeAt, offsetOf,
        zoomBy, resetZoom, setDensity, deleteChecked, togglePlay, stopPlayback, moveActive,
        bind, stripWidth, persistFilters
    }
}

let shared = null

/** One instance per page, so a row's position survives a trip to the editor and back. */
export function quickStore() {
    if (!shared) shared = createQuickStore()
    return shared
}
