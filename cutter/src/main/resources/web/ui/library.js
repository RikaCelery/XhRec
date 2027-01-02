// The library list: filtering, paging, selection and deletion.
//
// Extracted from the editor's `setup()` because the quick-delete view is a second
// rendering of the same list, and two independent copies of this state would mean two
// offset counters over one server-side result — the exact shape of bug where "load more"
// silently skips a recording after a delete. Nothing here knows about either view:
//
//   * opening a recording is a view decision, so a row click is not handled here;
//   * a delete reports what the server confirmed gone and lets the caller react
//     (`confirmDelete` returns the ids), so the editor can close a recording that was
//     deleted behind it without this module reaching into editor state.
//
// One store instance is shared by the whole page (`libraryStore()`), so a filter chosen
// in one view is still set in the other.
import { computed, ref } from 'vue'

/** Page size of the editor's sidebar: a long scrolling list. */
export const LIBRARY_PAGE = 300
/**
 * Page size of the quick-delete view.
 *
 * Its rows each pull a strip of thumbnails, so one page is one screenful of work: 20 rows
 * × ~12 frames is 240 extractions, which is exactly the server's per-request cap
 * (`MAX_STRIP_FRAMES`) and a few seconds at `FRAME_CONCURRENCY = 4`.
 */
export const QUICK_PAGE = 20

export function createLibraryStore() {
    const health = ref(null)

    const items = ref([])
    /**
     * How many rows one page holds. A ref rather than a constant because the two views
     * ask for very different windows of the same sorted result.
     */
    const pageSize = ref(LIBRARY_PAGE)
    const libraryOffset = ref(0)
    const libraryDone = ref(false)
    /** Guards against a slow page landing after the filter changed under it. */
    let libraryGeneration = 0
    const libraryLoadingMore = ref(false)

    /**
     * Whether the server can actually unlink recordings.
     *
     * The media root is mounted read-only in the shipped deployment, and an unlink against
     * a read-only mount cannot succeed. Rather than offer a button that always fails, the
     * controls are disabled with the reason — the server probes the root on every request,
     * so flipping the mount to rw is picked up on the next reload without a restart.
     */
    const deleteEnabled = ref(false)
    const deleteBlockedReason = ref('')

    /** Ids ticked in the library for a bulk delete. */
    const checked = ref(new Set())
    /** Pending confirmation: { items: [...] } or null. Only the editor opens this. */
    const deletePrompt = ref(null)
    const deleting = ref(false)
    const deleteError = ref('')

    /**
     * Show only ticked recordings.
     *
     * Shared by both views: it is the same question in each ("what am I about to delete?"),
     * and the editor needs it to check a cross-page selection before confirming.
     */
    const onlyChecked = ref(false)

    /**
     * The row the keyboard is on.
     *
     * An id rather than an index, because the rendered list can be filtered (`onlyChecked`)
     * and paged: an index would point at a different recording the moment either changes.
     */
    const cursorId = ref('')

    /** What the list actually renders, in order. */
    const visibleItems = computed(() => onlyChecked.value
        ? items.value.filter(it => checked.value.has(it.id))
        : items.value)

    const rooms = ref([])
    const total = ref(0)
    const loading = ref(false)
    const scanning = ref(false)

    const q = ref('')
    const sort = ref('heat')
    const roomFilter = ref('')
    const eventsOnly = ref(true)

    async function loadHealth() {
        try { health.value = await (await fetch('/api/health')).json() } catch (e) { health.value = null }
    }

    /**
     * Loads one page of the library.
     *
     * `append` extends the list for infinite scroll; otherwise the page replaces it. A
     * generation counter is checked after the await because the filter can change while a
     * page is in flight, and a late response must not overwrite the newer result.
     */
    async function loadLibrary(append = false) {
        const generation = ++libraryGeneration
        if (append) libraryLoadingMore.value = true; else loading.value = true
        try {
            const offset = append ? libraryOffset.value : 0
            const r = await (await fetch('/api/library?' + queryParams(offset, pageSize.value))).json()
            if (generation !== libraryGeneration) return
            const page = r.items || []
            if (!append) {
                // The list was replaced, so every index now points somewhere else.
                anchorIndex = -1
            }
            items.value = append ? items.value.concat(page) : page
            libraryOffset.value = items.value.length
            total.value = r.total || 0
            libraryDone.value = items.value.length >= total.value || page.length === 0
            rooms.value = r.rooms || []
        } finally {
            if (generation === libraryGeneration) {
                loading.value = false
                libraryLoadingMore.value = false
            }
        }
    }

    /**
     * The filter as query parameters.
     *
     * One builder for both readers of the list: the rows (`loadLibrary`) and "select all
     * matching", which must tick exactly what the filter matches rather than what happens to
     * be loaded.
     */
    function queryParams(offset, limit) {
        const p = new URLSearchParams({ sort: sort.value, limit: String(limit), offset: String(offset) })
        if (q.value.trim()) p.set('q', q.value.trim())
        if (roomFilter.value) p.set('room', roomFilter.value)
        if (eventsOnly.value) p.set('hasEvents', 'true')
        return p
    }

    /** Re-reads the list from page 1 (filter, sort or page size changed, or after a rescan). */
    async function reloadLibrary() {
        libraryOffset.value = 0
        libraryDone.value = false
        // A filter change does not un-tick anything. The selection is a set of ids, so it
        // survives the list being replaced — dropping twenty ticks because the user refined
        // the search (or sorted by date) is the kind of silent loss that makes a batch
        // delete untrustworthy. Only the *anchor* has to go: it is an index into a list that
        // no longer exists.
        anchorIndex = -1
        await loadLibrary(false)
    }

    /** Infinite scroll: pulls the next page when the list nears its end. */
    function onLibraryScroll(e) {
        if (libraryDone.value || loading.value || libraryLoadingMore.value) return
        const el = e.target
        if (el.scrollHeight - el.scrollTop - el.clientHeight < 600) loadLibrary(true)
    }

    async function loadConfig() {
        try {
            const c = await (await fetch('/api/config')).json()
            deleteEnabled.value = !!c.deleteEnabled
            deleteBlockedReason.value = c.deleteBlockedReason || ''
        } catch (e) { deleteEnabled.value = false }
    }

    /** Total bytes of a selection, for the delete copy. */
    function pendingBytes(list) {
        return (list || []).reduce((n, it) => n + (it.sizeBytes || 0), 0)
    }

    /**
     * Selection anchor: the row a shift-range extends from.
     *
     * Held as an index rather than an id so a range is a slice of the list the user is
     * actually looking at. It is reset whenever the list is replaced — after a filter
     * change or a delete the old index points at a different recording, and extending from
     * it would select an arbitrary run.
     */
    let anchorIndex = -1

    /**
     * Metadata for ticked recordings, by id.
     *
     * The selection outlives the loaded page now (see [selectAllMatching]), so the rows can
     * no longer be the only source of names and sizes: a recording that was never rendered
     * still has to be named, sized and totalled in the confirmation dialog.
     */
    const checkedMeta = ref({})

    function remember(itemsToRemember) {
        const next = { ...checkedMeta.value }
        for (const item of itemsToRemember) {
            if (item && item.id) next[item.id] = item
        }
        checkedMeta.value = next
    }

    /** The current selection as a list of items, in list order. */
    function checkedItems() {
        const loaded = new Map(items.value.map(it => [it.id, it]))
        return [...checked.value].map(id => checkedMeta.value[id] || loaded.get(id) || { id, fileName: id })
    }

    /** How many ticked recordings are not in the current result (shown to the user). */
    function checkedOffPage() {
        const here = items.value.filter(it => checked.value.has(it.id)).length
        return Math.max(0, checked.value.size - here)
    }

    // ------------------------------------------------------------- keyboard cursor
    function cursorItem() {
        const list = visibleItems.value
        return list.find(it => it.id === cursorId.value) || null
    }

    /**
     * Moves the cursor by [delta] rows of what is on screen, clamped to the list.
     *
     * "On screen" matters: with `onlyChecked` filtering the list, stepping through the rows
     * the user can see is the only interpretation that matches the keys they pressed.
     */
    function moveCursor(delta) {
        const list = visibleItems.value
        if (!list.length) return null
        const current = list.findIndex(it => it.id === cursorId.value)
        const next = Math.min(list.length - 1, Math.max(0, (current < 0 ? 0 : current + delta)))
        cursorId.value = list[next].id
        return list[next]
    }

    function setCursor(id) { if (id) cursorId.value = id }

    function cursorTo(which) {
        const list = visibleItems.value
        if (!list.length) return null
        const item = which === 'first' ? list[0] : list[list.length - 1]
        cursorId.value = item.id
        return item
    }

    /** Extends the selection from the anchor to the row the cursor is on. */
    function selectRangeTo(id) {
        const index = items.value.findIndex(it => it.id === id)
        if (index < 0) return
        selectRange(index)
    }

    function clearChecked() {
        checked.value = new Set()
        checkedMeta.value = {}
        anchorIndex = -1
    }

    /** Ticks every row of the loaded page ("select what is in front of me"). */
    function toggleCheckAll() {
        if (checked.value.size === items.value.length) {
            clearChecked()
        } else {
            remember(items.value)
            checked.value = new Set(items.value.map(it => it.id))
            // No anchor: the whole list is selected, so there is no meaningful row for a
            // later shift-click to extend from.
            anchorIndex = -1
        }
    }

    /**
     * Ticks every recording the current filter matches, across pages.
     *
     * "Select all" on a list that shows one page at a time has to mean the *result*: with
     * 605 matches and 300 loaded, ticking the page and calling it "all selected" leaves 305
     * recordings out of a delete the user believes is complete. One request per 1000 ids
     * (the route's ceiling) is enough for this library and keeps the page from pulling
     * hundreds of rows into the DOM just to name them.
     */
    async function selectAllMatching() {
        const ids = new Set()
        const meta = []
        let offset = 0
        while (true) {
            const page = await (await fetch('/api/library?' + queryParams(offset, 1000))).json()
            const pageItems = page.items || []
            for (const item of pageItems) { ids.add(item.id); meta.push(item) }
            offset += pageItems.length
            if (!pageItems.length || offset >= (page.total || 0)) break
        }
        remember(meta)
        checked.value = ids
        anchorIndex = -1
        return ids.size
    }

    /** The header's "select all" for the editor: the whole result, or nothing if it is all ticked. */
    async function toggleSelectAllMatching() {
        if (checked.value.size && checked.value.size >= total.value) { clearChecked(); return 0 }
        return selectAllMatching()
    }

    /** Selects the inclusive run between the anchor and [index]. */
    function selectRange(index) {
        if (anchorIndex < 0 || anchorIndex >= items.value.length) {
            anchorIndex = index
            remember([items.value[index]])
            checked.value = new Set([items.value[index].id])
            return
        }
        const from = Math.min(anchorIndex, index)
        const to = Math.max(anchorIndex, index)
        const run = items.value.slice(from, to + 1)
        remember(run)
        checked.value = new Set(run.map(it => it.id))
    }

    /**
     * Checkbox click, in either view. Shift extends a range from the anchor; any other click
     * — with or without Ctrl — *toggles this row's tick*.
     *
     * A plain click used to mean "select only this row", the file-manager convention, which
     * made ticking several recordings a Ctrl-click exercise: five clicks on five checkboxes
     * left one selected. The gesture's purpose here is to tick several recordings for
     * deletion, so it accumulates, and the keyboard's `X` marks rows the same way.
     */
    function toggleCheckedId(id, event) {
        const index = items.value.findIndex(it => it.id === id)
        if (index < 0) return
        cursorId.value = id
        if (event && event.shiftKey) { selectRange(index); return }
        toggleSelected(id)
    }


    /**
     * Whether a click with [event]'s modifiers is a selection gesture rather than the
     * view's primary click. Shift/Cmd/Ctrl on a row toggle the selection, so a range can be
     * picked without aiming at the small checkbox; the caller decides what a plain click
     * does (the editor opens the recording, the quick view moves the indicator).
     */
    function selectionGesture(id, event) {
        if (!(event && (event.shiftKey || event.metaKey || event.ctrlKey))) return false
        event.preventDefault()
        toggleCheckedId(id, event)
        return true
    }

    /**
     * Flips one recording's tick by id, keeping the rest of the selection.
     *
     * The editor gets this from a Cmd/Ctrl click; the quick view needs it for `X`, where
     * the gesture has no modifier to carry the intent and replacing the whole selection
     * would make marking several rows a chore.
     */
    function toggleSelected(id) {
        const item = items.value.find(it => it.id === id)
        if (item) remember([item])
        const next = new Set(checked.value)
        if (next.has(id)) next.delete(id); else next.add(id)
        checked.value = next
        anchorIndex = items.value.findIndex(it => it.id === id)
    }

    /** Opens the confirmation for either one recording or the current selection. */
    function askDelete(list) {
        const targets = (Array.isArray(list) ? list : [list]).filter(Boolean)
        if (!targets.length) return
        deleteError.value = ''
        deletePrompt.value = { items: targets }
    }

    /**
     * Removes the rows the server confirmed gone from the list, the selection and the
     * paging bookkeeping. Shared by the confirming and the no-confirm delete paths,
     * because getting the offset correction wrong here is what makes the next "load more"
     * skip a recording.
     */
    function applyRemovals(gone) {
        const removedHere = items.value.filter(it => gone.has(it.id)).length
        items.value = items.value.filter(it => !gone.has(it.id))
        const next = new Set(checked.value)
        gone.forEach(id => next.delete(id))
        checked.value = next
        // Row indices shifted, so an anchor from before the delete now points at a
        // different recording; drop it rather than extend from the wrong place.
        anchorIndex = -1
        total.value = Math.max(0, total.value - gone.size)
        // Deleting shifts every later row one position earlier on the server, so the loaded
        // window must shrink with it.
        libraryOffset.value = Math.max(0, libraryOffset.value - removedHere)
    }

    /** The server's refusal reason for one recording, as a line a human can act on. */
    async function failureLine(response, item) {
        const body = await response.json().catch(() => null)
        return item.fileName + ': ' + ((body && (body.detail || body.error)) || ('HTTP ' + response.status))
    }

    /**
     * Deletes one recording, returning whether it is gone and — when the media root
     * refused it for permission reasons — whether that is a *mount* problem rather than a
     * per-file one. A read-only mount fails every remaining delete the same way, so the
     * caller should stop rather than repeat the same error N times.
     */
    async function deleteOne(item, failures) {
        try {
            const r = await fetch('/api/media/' + item.id, { method: 'DELETE' })
            if (r.ok) return { gone: true, permissionDenied: false }
            failures.push(await failureLine(r, item))
            return { gone: false, permissionDenied: r.status === 409 }
        } catch (e) {
            failures.push(item.fileName + ': ' + e.message)
            return { gone: false, permissionDenied: false }
        }
    }

    /**
     * Confirming delete: removes everything [deletePrompt] names, then reports.
     *
     * Returns the set of ids the server confirmed gone, so the caller can drop a deleted
     * recording that is still open behind the dialog. Failures stay in `deleteError` and
     * leave the dialog open with the failed rows in it.
     */
    async function confirmDelete() {
        const targets = deletePrompt.value ? deletePrompt.value.items : []
        const gone = new Set()
        if (!targets.length) return gone
        deleting.value = true
        deleteError.value = ''
        const failures = []
        for (const it of targets) {
            const outcome = await deleteOne(it, failures)
            if (outcome.gone) gone.add(it.id)
        }
        deleting.value = false
        applyRemovals(gone)
        if (failures.length) {
            // Keep the dialog open so the reason stays readable and the failed rows are
            // still visible in the list behind it.
            deleteError.value = failures.join('\n')
            deletePrompt.value = { items: targets.filter(it => !gone.has(it.id)) }
            if (!deletePrompt.value.items.length) deletePrompt.value = null
        } else {
            deletePrompt.value = null
            deleteError.value = ''
        }
        return gone
    }

    /**
     * No-confirm delete of the current selection, for the quick-delete view.
     *
     * Serial on purpose: the host's disks are already busy seeking frames, and a failed
     * batch is far easier to read one file at a time. Each row is dropped from the list as
     * soon as the server confirms it, so the user watches the list shrink instead of
     * waiting on a spinner, `onProgress(done, total)` drives that readout, and a
     * permission refusal stops the run — every remaining delete would fail identically.
     *
     * Returns { deleted, failures, stopped }.
     */
    async function deleteCheckedNow({ onProgress } = {}) {
        const targets = checkedItems()
        const failures = []
        const gone = new Set()
        let stopped = false
        deleting.value = true
        deleteError.value = ''
        try {
            for (let i = 0; i < targets.length; i++) {
                const outcome = await deleteOne(targets[i], failures)
                if (outcome.gone) {
                    gone.add(targets[i].id)
                    // Drop it now rather than at the end: this is the list the user is
                    // watching, and the byte total has to shrink with it.
                    applyRemovals(new Set([targets[i].id]))
                }
                if (onProgress) onProgress(i + 1, targets.length, targets[i], outcome)
                if (outcome.permissionDenied) { stopped = true; break }
            }
        } finally {
            deleting.value = false
        }
        if (failures.length) deleteError.value = failures.join('\n')
        return { deleted: gone, failures, stopped }
    }

    async function rescan() {
        scanning.value = true
        const gen = health.value ? health.value.generation : 0
        await fetch('/api/library/scan', { method: 'POST' })
        const started = Date.now()
        while (Date.now() - started < 600000) {
            await new Promise(r => setTimeout(r, 1500))
            await loadHealth()
            if (health.value && health.value.generation !== gen && !health.value.scanning) break
        }
        scanning.value = false
        await loadConfig()
        await reloadLibrary()
    }

    return {
        health, items, total, rooms, loading, scanning, pageSize,
        q, sort, roomFilter, eventsOnly,
        checked, deletePrompt, deleting, deleteError, deleteEnabled, deleteBlockedReason,
        libraryOffset, libraryDone, libraryLoadingMore,
        loadHealth, loadLibrary, reloadLibrary, onLibraryScroll, loadConfig, rescan,
        pendingBytes, checkedItems, clearChecked, toggleCheckAll, toggleCheckedId,
        checkedMeta, checkedOffPage, selectAllMatching, toggleSelectAllMatching,
        onlyChecked, visibleItems, cursorId, cursorItem, moveCursor, setCursor, cursorTo, selectRangeTo,
        selectRange, selectionGesture, toggleSelected, askDelete, confirmDelete, deleteCheckedNow
    }
}

let shared = null

/**
 * The one store for this page. A module-level singleton rather than per-view state: only
 * one view is mounted at a time, and the point of the extraction is that both of them read
 * and write one list.
 */
export function libraryStore() {
    if (!shared) shared = createLibraryStore()
    return shared
}
