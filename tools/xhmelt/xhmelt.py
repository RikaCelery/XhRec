#!/usr/bin/env python3
"""
xhmelt.py
----------------
Generates a Shotcut-compatible .mlt project file from a set of
stream recordings and their companion .event files.

File naming convention:
    {roomName}-{yyyy-mm-dd-hhmmss}-{duration}.mp4
    {roomName}-{yyyy-mm-dd-hhmmss}-{duration}.mp4.event

Event file format: newline-delimited JSON objects, each with a
"recordedAt" (ISO 8601 UTC) timestamp and a "type" field.

Tracks produced:
    V1  video clips (gaps between recordings preserved)
    V2  tip overlays            (top left)
    V3  goal / show overlays    (top right, below the tips band)
    V4  info overlay            (lower left title that fades out,
                                 lower right running clock timer)

The V4 timer starts at the filename time of the first video and runs
across the whole timeline (including gaps).  Shotcut limits a generated
clip to 4 hours, so V4 is built from as many <=4h segments as needed,
each with its timer offset advanced to stay continuous.

Output formats (--format):
    shotcut   (default)  a Shotcut .mlt project
    kdenlive             a Kdenlive .kdenlive project, same tracks and timing

Requires ffprobe (part of ffmpeg) to be installed and on PATH.

Usage:
    python xhmelt.py [directory] [--format shotcut|kdenlive] [--output FILE] [--fps N]
"""

import argparse
import json
import math as _math
import re
import struct
import subprocess
import sys
import time
import uuid
import zlib
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone
from fractions import Fraction
from pathlib import Path

# ---------------------------------------------------------------------------
# Marker colours  (Shotcut ARGB hex)
# ---------------------------------------------------------------------------
COLOUR_TIP     = "#00cc44"   # green  – tips
COLOUR_GOAL    = "#ff9900"   # orange – goal changes
COLOUR_PRIVATE = "#cc0000"   # red    – private show events

# Shotcut limits a generated clip to 4 hours.
INFO_SEGMENT_MAX_SECONDS = 4 * 3600

# Info-overlay geometry below is authored for a 1280x720 frame (matching
# the sample project) and scaled to the actual profile width.
INFO_REF_WIDTH = 1280


# ---------------------------------------------------------------------------
# State Tracking for Goals
# ---------------------------------------------------------------------------

class GoalTracker:
    """Tracks state across GoalChanged events to filter out intermediate progress."""
    def __init__(self):
        self.expecting_new: bool = True
        self.current_desc: str | None = None

    def process(self, data: dict) -> tuple[bool, str]:
        g = data.get("goal") or {}
        desc = g.get("description") or "goal"
        left_raw = g.get("left", "?")
        left_str = str(left_raw).strip()
        total = g.get("goal", "?")
        spent = g.get("spent", "?")

        is_completed = (left_str == "0")
        is_new = self.expecting_new or (self.current_desc is not None and desc != self.current_desc)

        if is_new or is_completed:
            if is_completed:
                self.expecting_new = True
                self.current_desc = None
            else:
                self.expecting_new = False
                self.current_desc = desc

            label = f"Goal '{desc}' \u2013 {spent}/{total} (need {left_str})"
            return True, label

        return False, ""


# ---------------------------------------------------------------------------
# ffprobe
# ---------------------------------------------------------------------------

def check_ffprobe() -> None:
    try:
        subprocess.run(["ffprobe", "-version"], capture_output=True, check=True)
    except FileNotFoundError:
        print(
            "Error: ffprobe not found.\n"
            "Install ffmpeg from https://ffmpeg.org/download.html and add to PATH.",
            file=sys.stderr,
        )
        sys.exit(1)


def probe_video(path: Path) -> dict:
    cmd = [
        "ffprobe", "-v", "quiet",
        "-print_format", "json",
        "-show_streams", "-show_format",
        str(path),
    ]
    try:
        result = subprocess.run(cmd, capture_output=True, text=True, check=True)
    except FileNotFoundError:
        raise RuntimeError("ffprobe not found on PATH.")
    except subprocess.CalledProcessError as exc:
        raise RuntimeError(f"ffprobe failed on '{path.name}':\n{exc.stderr.strip()}")

    data = json.loads(result.stdout)
    vs = next((s for s in data.get("streams", []) if s.get("codec_type") == "video"), None)
    if vs is None:
        raise RuntimeError(f"No video stream in '{path.name}'.")

    fmt = data.get("format", {})
    duration = float(vs.get("duration") or fmt.get("duration", 0))
    fps      = float(Fraction(vs.get("r_frame_rate", "30/1")))
    return {
        "duration": duration,
        "fps":      fps,
        "width":    int(vs.get("width",  1280)),
        "height":   int(vs.get("height",  720)),
        "codec":    vs.get("codec_name", "h264"),
    }


# ---------------------------------------------------------------------------
# Time helpers & Filename Parsing
# ---------------------------------------------------------------------------

def t(seconds: float) -> str:
    seconds = max(0.0, seconds)
    h = int(seconds // 3600)
    m = int((seconds % 3600) // 60)
    s = seconds % 60
    return f"{h:02d}:{m:02d}:{s:06.3f}"


FILENAME_RE = re.compile(
    r"^(?P<room>.+?)-(?P<ts>\d{4}-\d{2}-\d{2}-\d{6})-(?P<dur>.+)\.mp4$",
    re.IGNORECASE,
)


def parse_filename_ts(name: str) -> datetime | None:
    m = FILENAME_RE.match(Path(name).name)
    if not m:
        return None
    try:
        dt = datetime.strptime(m.group("ts"), "%Y-%m-%d-%H%M%S")
        return dt.replace(tzinfo=timezone.utc)
    except ValueError:
        return None


def parse_filename_room(name: str) -> str | None:
    """Model/room name from the filename, tidied for on-screen display."""
    m = FILENAME_RE.match(Path(name).name)
    if not m:
        return None
    return m.group("room").rstrip("_-") or m.group("room")


def first_event_utc(events: list[dict]) -> datetime | None:
    for ev in events:
        ts = ev.get("recordedAt", "")
        if ts:
            try:
                return parse_iso(ts)
            except Exception:
                pass
    return None


TIMESTAMP_PATHS = [
    ["message", "createdAt"],
    ["show",    "createdAt"],
    ["statusChangedAt"],
    ["startedAt"],
    ["createdAt"],
    ["deletedAt"],
]


def parse_iso(ts: str) -> datetime:
    try:
        return datetime.fromisoformat(ts.rstrip("Z")).replace(tzinfo=timezone.utc)
    except ValueError:
        ts = ts.rstrip("Z").split(".")[0]
        return datetime.strptime(ts, "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc)


def _resolve(obj: dict, path: list[str]):
    cur = obj
    for key in path:
        if not isinstance(cur, dict):
            return None
        cur = cur.get(key)
    return cur


def _find_occurrence(data: dict) -> datetime | None:
    for path in TIMESTAMP_PATHS:
        val = _resolve(data, path)
        if isinstance(val, str) and val:
            try:
                return parse_iso(val)
            except Exception:
                pass
    return None


def _unwrap(raw: dict) -> tuple[str, dict]:
    push = raw.get("push")
    if isinstance(push, dict):
        channel = push.get("channel", "unknown").split("@")[0]
        data = push.get("pub", {}).get("data", {})
        return channel, data if isinstance(data, dict) else {}

    etype = raw.get("type")
    data  = raw.get("data")
    if etype and isinstance(data, dict):
        return etype, data

    return (etype or "unknown"), raw


def load_events(path: Path) -> list[dict]:
    events = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                try:
                    events.append(json.loads(line))
                except json.JSONDecodeError:
                    pass
    return events


# ---------------------------------------------------------------------------
# Event → marker
# ---------------------------------------------------------------------------

def tip_display_duration(amount: int | float, max_dur: float = 4.0) -> float:
    if amount <= 0:
        return 1.0
    dur = 1.0 + (max_dur - 1.0) * _math.log(max(amount, 1)) / _math.log(100)
    return max(1.0, min(max_dur, dur))


def describe_event(raw: dict, goal_tracker: GoalTracker | None = None) -> tuple[str, str, datetime | None, int | None] | None:
    """Return (label, colour, occurrence_dt, tip_amount) or None."""
    channel, data = _unwrap(raw)
    channel_lc = channel.lower()

    if channel_lc == "newchatmessage":
        msg     = data.get("message", {}) if isinstance(data.get("message"), dict) else {}
        mtype   = (msg.get("type") or "").lower()
        details = msg.get("details") or {}
        user    = (msg.get("userData") or {}).get("username", "?")
        occ     = _find_occurrence(data)

        if mtype in ("tip", "privatetip", "usertipped"):
            raw_amount = details.get("amount")
            try:
                amount = int(raw_amount)
            except (TypeError, ValueError):
                amount = None
            body  = (details.get("body") or "").strip()
            label = f"Tip {raw_amount}tk \u2013 {user}"
            if body:
                label += f': "{body}"'
            return label, COLOUR_TIP, occ, amount

        return None

    if channel_lc == "goalchanged":
        if goal_tracker is None:
            goal_tracker = GoalTracker()
        should_emit, label = goal_tracker.process(data)
        if should_emit:
            occ = _find_occurrence(data)
            return label, COLOUR_GOAL, occ, None
        return None

    if channel_lc in ("privatestartedv3", "privateendedv3"):
        label = "Private show started" if "started" in channel_lc else "Private show ended"
        occ   = _find_occurrence(data)
        return label, COLOUR_PRIVATE, occ, None

    return None


# ---------------------------------------------------------------------------
# Overlay text builders
# ---------------------------------------------------------------------------

def _make_text_producer(
    mlt: ET.Element,
    producer_id: str,
    filter_id: str,
    label: str,
    total_dur: float,
    frame: float,
    halign: str,
    valign: str,
    vsize: str,
    vpos: str,
    hsize: str = "1280",
    hpos: str = "0",
) -> None:
    tp = ET.SubElement(mlt, "producer", {
        "id":  producer_id,
        "out": t(total_dur - frame),
    })
    ET.SubElement(tp, "property", {"name": "length"}).text      = t(total_dur)
    ET.SubElement(tp, "property", {"name": "eof"}).text         = "pause"
    ET.SubElement(tp, "property", {"name": "mlt_service"}).text = "color"
    ET.SubElement(tp, "property", {"name": "resource"}).text    = "0x00000000"
    ET.SubElement(tp, "property", {"name": "aspect_ratio"}).text = "1"
    ET.SubElement(tp, "property", {"name": "mlt_image_format"}).text = "rgba"
    ET.SubElement(tp, "property", {"name": "shotcut:caption"}).text = "transparent"
    ET.SubElement(tp, "property", {"name": "shotcut:detail"}).text = "transparent"
    ET.SubElement(tp, "property", {"name": "ignore_points"}).text = "0"
    ET.SubElement(tp, "property", {"name": "xml"}).text = "was here"
    ET.SubElement(tp, "property", {"name": "seekable"}).text = "1"
    ET.SubElement(tp, "property", {"name": "meta.shotcut.vui"}).text = "1"

    filt = ET.SubElement(tp, "filter", {"id": filter_id})
    ET.SubElement(filt, "property", {"name": "mlt_service"}).text = "dynamictext"
    ET.SubElement(filt, "property", {"name": "shotcut:filter"}).text = "dynamicText"
    ET.SubElement(filt, "property", {"name": "shotcut:usePointSize"}).text = "1"
    ET.SubElement(filt, "property", {"name": "shotcut:pointSize"}).text = "34"
    ET.SubElement(filt, "property", {"name": "geometry"}).text    = f"{hpos} {vpos} {hsize} {vsize} 1"
    ET.SubElement(filt, "property", {"name": "argument"}).text    = label
    ET.SubElement(filt, "property", {"name": "size"}).text        = "34"
    ET.SubElement(filt, "property", {"name": "weight"}).text      = "700"
    ET.SubElement(filt, "property", {"name": "family"}).text      = "Arial"
    ET.SubElement(filt, "property", {"name": "fgcolour"}).text    = "#ffffffff"
    ET.SubElement(filt, "property", {"name": "bgcolour"}).text    = "#00000000"
    ET.SubElement(filt, "property", {"name": "olcolour"}).text    = "#ff000000"
    ET.SubElement(filt, "property", {"name": "outline"}).text     = "1"
    ET.SubElement(filt, "property", {"name": "halign"}).text      = halign
    ET.SubElement(filt, "property", {"name": "valign"}).text      = valign
    ET.SubElement(filt, "property", {"name": "pad"}).text         = "10"


def _build_overlay_playlist(
    mlt: ET.Element,
    playlist_id: str,
    track_name: str,
    markers: list[dict],
    frame: float,
    total_dur: float,
    chain_prefix: str,
    halign: str,
    valign: str,
    vsize: str,
    vpos: str,
    hsize: str = "1280",
    hpos: str = "0",
) -> None:
    if not markers:
        pl = ET.SubElement(mlt, "playlist", {"id": playlist_id})
        ET.SubElement(pl, "property", {"name": "shotcut:video"}).text = "1"
        ET.SubElement(pl, "property", {"name": "shotcut:name"}).text  = track_name
        if total_dur > 0:
            ET.SubElement(pl, "blank", {"length": t(total_dur - frame)})
        return

    markers = sorted(markers, key=lambda m: m["time"])

    actual_starts: list[float] = []
    overlay_end = 0.0
    for marker in markers:
        start = max(marker["time"], overlay_end)
        actual_starts.append(start)
        overlay_end = start + marker["dur"]

    for mi, marker in enumerate(markers):
        _make_text_producer(
            mlt,
            producer_id  = f"{chain_prefix}{mi}",
            filter_id    = f"filter_{chain_prefix}{mi}",
            label        = marker["label"],
            total_dur    = total_dur,
            frame        = frame,
            halign       = halign,
            valign       = valign,
            vsize        = vsize,
            vpos         = vpos,
            hpos         = hpos,
            hsize        = hsize,
        )

    pl = ET.SubElement(mlt, "playlist", {"id": playlist_id})
    ET.SubElement(pl, "property", {"name": "shotcut:video"}).text = "1"
    ET.SubElement(pl, "property", {"name": "shotcut:name"}).text  = track_name

    cursor = 0.0
    for mi, start in enumerate(actual_starts):
        dur = markers[mi]["dur"]
        gap = start - cursor

        if gap > frame / 2:
            ET.SubElement(pl, "blank", {"length": t(gap)})

        ET.SubElement(pl, "entry", {
            "producer": f"{chain_prefix}{mi}",
            "in":       t(start),
            "out":      t(start + dur - frame),
        })

        cursor = start + dur

    if total_dur > cursor:
        ET.SubElement(pl, "blank", {"length": t(total_dur - cursor)})


def _build_info_playlist(
    mlt: ET.Element,
    playlist_id: str,
    track_name: str,
    model_name: str,
    date_text: str,
    clock_start_seconds: float,
    total_dur: float,
    frame: float,
    width: int,
    title_hold: float,
    title_fade: float,
    seg_max: float = INFO_SEGMENT_MAX_SECONDS,
) -> None:
    """
    Info layer (modelled on a hand-built Shotcut project):

      * lower left : "<model> - <yyyy/mm/dd>" (dynamictext), fully visible for
                     `title_hold` s then faded to 0 over `title_fade` s using an
                     opacity keyframe string.  First segment only.
      * lower right: running timer (timer filter, HH:MM:SS) whose `offset` is the
                     wall-clock time of the first video's filename, so it reads as
                     the time of day the recording started and keeps counting
                     through gaps.

    A generated clip is limited to 4 h in Shotcut, so the layer is split into
    segments of at most `seg_max` seconds; each later segment's timer offset is
    advanced by the elapsed time so the clock never restarts.
    """
    sx = width / INFO_REF_WIDTH

    def sc(v: float) -> int:
        return int(round(v * sx))

    seg_len = float(seg_max)
    n_seg = max(1, int(_math.ceil(total_dur / seg_len))) if total_dur > 0 else 1

    # Title fade: 1 until `title_hold`, linear to 0 at hold + fade.
    opacity = (
        f"{t(0)}=1;{t(title_hold)}=1;{t(title_hold + title_fade)}=0"
    )

    pl_entries: list[tuple[str, str, str]] = []   # (producer_id, in, out)

    for si in range(n_seg):
        seg_start = si * seg_len
        this_len  = min(seg_len, total_dur - seg_start) if total_dur > 0 else seg_len
        pid = f"info_producer{si}"

        tp = ET.SubElement(mlt, "producer", {
            "id":  pid,
            "in":  t(0),
            "out": t(seg_len - frame),
        })
        ET.SubElement(tp, "property", {"name": "length"}).text           = t(seg_len)
        ET.SubElement(tp, "property", {"name": "eof"}).text              = "pause"
        ET.SubElement(tp, "property", {"name": "mlt_service"}).text      = "color"
        ET.SubElement(tp, "property", {"name": "resource"}).text         = "0x00000000"
        ET.SubElement(tp, "property", {"name": "aspect_ratio"}).text     = "1"
        ET.SubElement(tp, "property", {"name": "mlt_image_format"}).text = "rgba"
        ET.SubElement(tp, "property", {"name": "shotcut:caption"}).text  = "transparent"
        ET.SubElement(tp, "property", {"name": "shotcut:detail"}).text   = "transparent"
        ET.SubElement(tp, "property", {"name": "ignore_points"}).text    = "0"
        ET.SubElement(tp, "property", {"name": "xml"}).text              = "was here"
        ET.SubElement(tp, "property", {"name": "seekable"}).text         = "1"

        # ── lower-left title (first segment only) ────────────────────────────
        if si == 0:
            f1 = ET.SubElement(tp, "filter", {
                "id": f"filter_info_title{si}", "out": t(seg_len - frame),
            })
            for name, val in (
                ("argument",              f"{model_name} - {date_text}"),
                ("geometry",              f"{sc(10)} {sc(610)} {sc(920)} {sc(100)} 1"),
                ("family",                "Liberation Sans"),
                ("size",                  str(sc(56))),
                ("weight",                "400"),
                ("style",                 "normal"),
                ("fgcolour",              "#ffffffff"),
                ("bgcolour",              "#00000000"),
                ("olcolour",              "#aa000000"),
                ("pad",                   "0"),
                ("halign",                "left"),
                ("valign",                "bottom"),
                ("outline",               "2"),
                ("underline",             "0"),
                ("strikethrough",         "0"),
                ("opacity",               opacity),
                ("mlt_service",           "dynamictext"),
                ("shotcut:filter",        "dynamicText"),
                ("shotcut:usePointSize",  "1"),
                ("shotcut:animIn",        t(0)),
                ("shotcut:animOut",       t(0)),
                ("shotcut:pointSize",     str(sc(42))),
                ("disable",               "0"),
            ):
                ET.SubElement(f1, "property", {"name": name}).text = val

        # ── lower-right timer (every segment, offset kept continuous) ────────
        f2 = ET.SubElement(tp, "filter", {
            "id": f"filter_info_timer{si}", "out": t(seg_len - frame),
        })
        for name, val in (
            ("format",                "HH:MM:SS"),
            ("start",                 t(0)),
            ("duration",              "10:00:10.000"),
            ("offset",                t(clock_start_seconds + seg_start)),
            ("speed",                 "1"),
            ("direction",             "up"),
            ("geometry",              f"{sc(960)} {sc(540)} {sc(320)} {sc(180)} 1"),
            ("family",                "Sans Serif"),
            ("size",                  str(sc(32))),
            ("weight",                "400"),
            ("style",                 "normal"),
            ("fgcolour",              "#ffffffff"),
            ("bgcolour",              "#00000000"),
            ("olcolour",              "#ff000000"),
            ("pad",                   "0"),
            ("halign",                "right"),
            ("valign",                "bottom"),
            ("outline",               "1"),
            ("underline",             "0"),
            ("strikethrough",         "0"),
            ("opacity",               "1"),
            ("mlt_service",           "timer"),
            ("shotcut:filter",        "timer"),
            ("shotcut:usePointSize",  "1"),
            ("shotcut:pointSize",     str(sc(24))),
        ):
            ET.SubElement(f2, "property", {"name": name}).text = val

        pl_entries.append((pid, t(0), t(this_len - frame)))

    pl = ET.SubElement(mlt, "playlist", {"id": playlist_id})
    ET.SubElement(pl, "property", {"name": "shotcut:video"}).text = "1"
    ET.SubElement(pl, "property", {"name": "shotcut:name"}).text  = track_name
    for pid, pin, pout in pl_entries:
        ET.SubElement(pl, "entry", {"producer": pid, "in": pin, "out": pout})


def _add_track_pair(
    tractor: ET.Element,
    playlist_id: str,
    a_track: int,
    b_track: int,
    tr_id_mix: str,
    tr_id_blend: str,
    hide_audio: bool = True,
) -> None:
    if hide_audio:
        ET.SubElement(tractor, "track", {"producer": playlist_id, "hide": "audio"})
    else:
        ET.SubElement(tractor, "track", {"producer": playlist_id})

    mix = ET.SubElement(tractor, "transition", {"id": tr_id_mix})
    ET.SubElement(mix, "property", {"name": "a_track"}).text       = str(a_track)
    ET.SubElement(mix, "property", {"name": "b_track"}).text       = str(b_track)
    ET.SubElement(mix, "property", {"name": "mlt_service"}).text   = "mix"
    ET.SubElement(mix, "property", {"name": "always_active"}).text = "1"
    ET.SubElement(mix, "property", {"name": "sum"}).text           = "1"

    blend = ET.SubElement(tractor, "transition", {"id": tr_id_blend})
    ET.SubElement(blend, "property", {"name": "a_track"}).text     = str(a_track)
    ET.SubElement(blend, "property", {"name": "b_track"}).text     = str(b_track)
    ET.SubElement(blend, "property", {"name": "mlt_service"}).text = "qtblend"
    ET.SubElement(blend, "property", {"name": "threads"}).text     = "0"
    ET.SubElement(blend, "property", {"name": "disable"}).text     = "0"


# ---------------------------------------------------------------------------
# MLT builder
# ---------------------------------------------------------------------------

def compute_timeline(
    videos: list[dict],
    fps_override: float | None,
    text_dur: float,
    tip_max_dur: float,
    event_delay: float,
) -> dict:
    """
    Format-independent timeline: frame rate / size, where each clip sits (with
    real-time gaps), total length, and the tip / status marker lists with their
    timeline positions and display durations.  Shared by every output writer.
    """
    max_probe = max(
        (v["probe"] for v in videos if v.get("probe")),
        key=lambda p: int(p.get("width", 0)) * int(p.get("height", 0)),
        default=None
    )
    fps    = fps_override if fps_override is not None else (max_probe["fps"] if max_probe else 30.0)
    width  = max_probe["width"]  if max_probe else 1280
    height = max_probe["height"] if max_probe else 720

    frame  = 1.0 / fps

    epoch = videos[0]["tz_start"]
    clip_layout: list[tuple[float, float | None]] = []

    for idx, vid in enumerate(videos):
        probe    = vid.get("probe")
        dur      = probe["duration"] if probe else None
        tz_start = vid["tz_start"]

        if dur is None:
            times = []
            for ev in vid["events"]:
                try:
                    times.append((parse_iso(ev["recordedAt"]) - tz_start).total_seconds())
                except Exception:
                    pass
            if times:
                dur = max(s for s in times if s >= 0) + 60.0
                print(f"  WARNING: no ffprobe for '{vid['path'].name}'; estimating {dur:.0f}s from events.", file=sys.stderr)

        tl_start = (tz_start - epoch).total_seconds()
        clip_layout.append((tl_start, dur))

    raw_video_dur = max((s + (d or 0.0) for s, d in clip_layout), default=0.0)
    timeline_padding = (event_delay + max(text_dur, tip_max_dur)) if raw_video_dur > 0 else 0.0
    total_dur = raw_video_dur + timeline_padding

    tip_markers:    list[dict] = []
    status_markers: list[dict] = []
    goal_tracker = GoalTracker()

    for idx, vid in enumerate(videos):
        tl_start, dur = clip_layout[idx]
        tz_start = vid["tz_start"]

        first_ev = first_event_utc(vid["events"])
        if first_ev is not None:
            hours_diff = round((first_ev - tz_start).total_seconds() / 3600.0)
            clip_anchor = tz_start + timedelta(hours=hours_diff)
        else:
            clip_anchor = tz_start

        for ev in vid["events"]:
            result = describe_event(ev, goal_tracker=goal_tracker)
            if result is None:
                continue
            label, colour, occ_dt, tip_amount = result

            try:
                ev_dt = occ_dt or parse_iso(ev.get("recordedAt", ""))
            except Exception:
                continue

            offset = (ev_dt - clip_anchor).total_seconds() + event_delay

            if offset < 0 or (dur and offset >= dur):
                continue

            marker = {
                "time":   tl_start + offset,
                "label":  label,
                "colour": colour,
            }

            if tip_amount is not None:
                marker["dur"] = tip_display_duration(tip_amount, max_dur=tip_max_dur)
                tip_markers.append(marker)
            else:
                marker["dur"] = text_dur
                status_markers.append(marker)

    tip_markers.sort(   key=lambda m: m["time"])
    status_markers.sort(key=lambda m: m["time"])
    all_markers = sorted(tip_markers + status_markers, key=lambda m: m["time"])

    return {
        "fps": fps, "width": width, "height": height, "frame": frame,
        "clip_layout": clip_layout, "total_dur": total_dur,
        "tip_markers": tip_markers, "status_markers": status_markers,
        "all_markers": all_markers,
    }


def build_mlt(
    videos: list[dict],
    fps_override: float | None = None,
    text_dur: float = 4.0,
    tip_max_dur: float = 4.0,
    event_delay: float = 7.0,
    info: dict | None = None,
) -> ET.Element:
    """
    `info` (optional) enables the V4 info layer:
        {"model": str, "date": str, "clock_start": float seconds,
         "hold": float, "fade": float}
    """
    from math import gcd

    tl = compute_timeline(videos, fps_override, text_dur, tip_max_dur, event_delay)
    fps, width, height, frame = tl["fps"], tl["width"], tl["height"], tl["frame"]
    clip_layout    = tl["clip_layout"]
    total_dur      = tl["total_dur"]
    tip_markers    = tl["tip_markers"]
    status_markers = tl["status_markers"]
    all_markers    = tl["all_markers"]

    frac   = Fraction(fps).limit_denominator(1001)
    fr_num = frac.numerator
    fr_den = frac.denominator
    g      = gcd(width, height)

    mlt = ET.Element("mlt", {
        "LC_NUMERIC": "C",
        "version":    "7.24.0",
        "title":      "Shotcut version 26.8.1",
        "producer":   "main_bin",
    })

    ET.SubElement(mlt, "profile", {
        "description":        f"{width}x{height} {fps:.5g}fps",
        "width":              str(width),
        "height":             str(height),
        "progressive":        "1",
        "sample_aspect_num":  "1",
        "sample_aspect_den":  "1",
        "display_aspect_num": str(width  // g),
        "display_aspect_den": str(height // g),
        "frame_rate_num":     str(fr_num),
        "frame_rate_den":     str(fr_den),
        "colorspace":         "709",
    })

    clip_outs = []
    for idx, vid in enumerate(videos):
        probe = vid.get("probe")
        dur   = probe["duration"] if probe else None
        out   = t(dur - frame) if dur else "999:00:00.000"
        clip_outs.append(out)

        chain = ET.SubElement(mlt, "chain", {"id": f"chain{idx}", "out": out})
        ET.SubElement(chain, "property", {"name": "length"}).text              = t(dur) if dur else "999:00:00.000"
        ET.SubElement(chain, "property", {"name": "eof"}).text                 = "pause"
        ET.SubElement(chain, "property", {"name": "resource"}).text            = str(vid["path"])
        ET.SubElement(chain, "property", {"name": "mlt_service"}).text         = "avformat-novalidate"
        ET.SubElement(chain, "property", {"name": "seekable"}).text            = "1"
        ET.SubElement(chain, "property", {"name": "audio_index"}).text         = "1"
        ET.SubElement(chain, "property", {"name": "video_index"}).text         = "0"
        ET.SubElement(chain, "property", {"name": "shotcut:skipConvert"}).text = "1"

    main_bin = ET.SubElement(mlt, "playlist", {"id": "main_bin"})
    ET.SubElement(main_bin, "property", {"name": "xml_retain"}).text = "1"
    for idx in range(len(videos)):
        ET.SubElement(main_bin, "entry", {
            "producer": f"chain{idx}",
            "in":       "00:00:00.000",
            "out":      clip_outs[idx],
        })

    black = ET.SubElement(mlt, "producer", {
        "id": "black", "in": "00:00:00.000", "out": "00:00:00.000",
    })
    black_length_prop = ET.SubElement(black, "property", {"name": "length"})
    black_length_prop.text = "00:00:00.000"
    ET.SubElement(black, "property", {"name": "eof"}).text              = "pause"
    ET.SubElement(black, "property", {"name": "resource"}).text         = "0"
    ET.SubElement(black, "property", {"name": "aspect_ratio"}).text     = "1"
    ET.SubElement(black, "property", {"name": "mlt_service"}).text      = "color"
    ET.SubElement(black, "property", {"name": "mlt_image_format"}).text = "rgba"
    ET.SubElement(black, "property", {"name": "set.test_audio"}).text   = "0"

    bg_pl = ET.SubElement(mlt, "playlist", {"id": "background"})
    bg_entry = ET.SubElement(bg_pl, "entry", {
        "producer": "black", "in": "00:00:00.000", "out": "00:00:00.000",
    })


    total_out = t(total_dur - frame) if total_dur else "00:00:00.000"
    black.set("out", total_out)
    black_length_prop.text = t(total_dur) if total_dur else "00:00:00.000"
    bg_entry.set("out", total_out)


    pl_video = ET.SubElement(mlt, "playlist", {"id": "playlist0"})
    ET.SubElement(pl_video, "property", {"name": "shotcut:video"}).text = "1"
    ET.SubElement(pl_video, "property", {"name": "shotcut:name"}).text  = "V1"

    v1_cursor = 0.0
    for idx, (tl_start, dur) in enumerate(clip_layout):
        gap = tl_start - v1_cursor
        if gap > frame / 2:
            ET.SubElement(pl_video, "blank", {"length": t(gap)})
        ET.SubElement(pl_video, "entry", {
            "producer": f"chain{idx}",
            "in":       "00:00:00.000",
            "out":      clip_outs[idx],
        })
        v1_cursor = tl_start + (dur if dur else 0.0)

    _build_overlay_playlist(
        mlt, "playlist1", "Tips (V2)",
        tip_markers, frame, total_dur,
        chain_prefix="tip_chain",
        halign="left", valign="top", vsize="70", vpos="0",
        hpos="0", hsize=str(width),
    )

    _build_overlay_playlist(
        mlt, "playlist2", "Status (V3)",
        status_markers, frame, total_dur,
        chain_prefix="status_chain",
        halign="right", valign="top", vsize="70", vpos="70",
        hpos="0", hsize=str(width),
    )

    if info is not None:
        _build_info_playlist(
            mlt, "playlist3", "Info (V4)",
            model_name=info["model"],
            date_text=info["date"],
            clock_start_seconds=info["clock_start"],
            total_dur=total_dur,
            frame=frame,
            width=width,
            title_hold=info["hold"],
            title_fade=info["fade"],
            seg_max=info.get("seg_max", INFO_SEGMENT_MAX_SECONDS),
        )

    tractor = ET.SubElement(mlt, "tractor", {
        "id":    "tractor0",
        "title": "Shotcut version 26.8.1",
        "in":    "00:00:00.000",
        "out":   t(total_dur - frame) if total_dur else "00:00:00.000",
    })
    ET.SubElement(tractor, "property", {"name": "shotcut"}).text                      = "1"
    ET.SubElement(tractor, "property", {"name": "shotcut:projectAudioChannels"}).text = "2"
    ET.SubElement(tractor, "property", {"name": "shotcut:projectFolder"}).text        = "0"

    markers_el = ET.SubElement(tractor, "properties", {"name": "shotcut:markers"})
    for mi, marker in enumerate(all_markers):
        m_el = ET.SubElement(markers_el, "properties", {"name": str(mi)})
        ET.SubElement(m_el, "property", {"name": "text"}).text  = marker["label"]
        ET.SubElement(m_el, "property", {"name": "start"}).text = t(marker["time"])
        ET.SubElement(m_el, "property", {"name": "end"}).text   = t(marker["time"])
        ET.SubElement(m_el, "property", {"name": "color"}).text = marker["colour"]

    ET.SubElement(tractor, "track", {"producer": "background"})
    ET.SubElement(tractor, "track", {"producer": "playlist0"})

    mix0 = ET.SubElement(tractor, "transition", {"id": "transition0"})
    ET.SubElement(mix0, "property", {"name": "a_track"}).text       = "0"
    ET.SubElement(mix0, "property", {"name": "b_track"}).text       = "1"
    ET.SubElement(mix0, "property", {"name": "mlt_service"}).text   = "mix"
    ET.SubElement(mix0, "property", {"name": "always_active"}).text = "1"
    ET.SubElement(mix0, "property", {"name": "sum"}).text           = "1"

    comp0 = ET.SubElement(tractor, "transition", {"id": "transition1"})
    ET.SubElement(comp0, "property", {"name": "a_track"}).text     = "0"
    ET.SubElement(comp0, "property", {"name": "b_track"}).text     = "1"
    ET.SubElement(comp0, "property", {"name": "mlt_service"}).text = "qtblend"
    ET.SubElement(comp0, "property", {"name": "threads"}).text     = "0"
    ET.SubElement(comp0, "property", {"name": "disable"}).text     = "1"

    _add_track_pair(tractor, "playlist1", 1, 2, "transition2", "transition3")
    _add_track_pair(tractor, "playlist2", 2, 3, "transition4", "transition5")
    if info is not None:
        _add_track_pair(tractor, "playlist3", 3, 4, "transition6", "transition7")

    return mlt


# ---------------------------------------------------------------------------
# Kdenlive writer
# ---------------------------------------------------------------------------
#
# Structure modelled on a project saved by Kdenlive 26.08 (document version 1.1):
#   bin clips -> one tractor per timeline track (two playlists each) ->
#   a sequence tractor holding all tracks + audio mix / qtblend transitions ->
#   main_bin playlist -> project tractor.
# Text is drawn by dynamictext / timer filters on a transparent image clip, as in
# the sample.  Timeline markers become Kdenlive guides (JSON, positions in frames).

KD_REF_WIDTH = 1920            # sizes below are authored for a 1920-wide frame
KD_FONT      = "DejaVu Sans"
KD_VERSION   = "26.08.3"

KD_GUIDE_CATEGORIES = [
    {"color": "#9b59b6", "comment": "Category 1", "index": 0},
    {"color": "#3daee9", "comment": "Category 2", "index": 1},
    {"color": "#1abc9c", "comment": "Category 3", "index": 2},
    {"color": "#1cdc9a", "comment": "Category 4", "index": 3},
    {"color": "#c9ce3b", "comment": "Category 5", "index": 4},
    {"color": "#fdbc4b", "comment": "Category 6", "index": 5},
    {"color": "#f39c1f", "comment": "Category 7", "index": 6},
    {"color": "#f47750", "comment": "Category 8", "index": 7},
    {"color": "#da4453", "comment": "Category 9", "index": 8},
]

# Guide category per marker kind, following the sample project:
# 0 = tip, 1 = goal, 8 = chapter (show status).
KD_GUIDE_TYPE = {COLOUR_TIP: 0, COLOUR_GOAL: 1, COLOUR_PRIVATE: 8}


def _kd_profile_name(width: int, height: int, fps: float) -> str:
    """Stock MLT profile name for common sizes/rates, else '' (profile element still defines it)."""
    if (width, height) not in ((1920, 1080), (1280, 720)):
        return ""
    if abs(fps - 30000 / 1001) < 0.01:
        suffix = "2997"
    elif abs(fps - 60000 / 1001) < 0.01:
        suffix = "5994"
    elif round(fps) in (24, 25, 30, 50, 60) and abs(fps - round(fps)) < 0.01:
        suffix = str(int(round(fps)))
    else:
        return ""
    return f"atsc_{height}p_{suffix}"


def _write_transparent_png(path: Path, width: int, height: int) -> None:
    """Write a fully transparent RGBA PNG (stdlib only) used as the text carrier clip."""
    row = b"\x00" + b"\x00" * (width * 4)          # filter byte + transparent pixels
    raw = row * height

    def chunk(tag: bytes, data: bytes) -> bytes:
        return (struct.pack(">I", len(data)) + tag + data
                + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))

    png = (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw, 9))
        + chunk(b"IEND", b"")
    )
    path.write_bytes(png)


def _kd_prop(parent: ET.Element, name: str, text: str | None = "") -> ET.Element:
    el = ET.SubElement(parent, "property", {"name": name})
    if text:
        el.text = text
    return el


def _kd_video_props(el: ET.Element, path: Path, length_f: int, kd_id: int,
                    control_uuid: str, file_size: int) -> None:
    for name, val in (
        ("length",                        str(length_f)),
        ("eof",                           "pause"),
        ("resource",                      str(path)),
        ("mlt_service",                   "avformat-novalidate"),
        ("seekable",                      "1"),
        ("format",                        "3"),
        ("audio_index",                   "1"),
        ("video_index",                   "0"),
        ("vstream",                       "0"),
        ("astream",                       "0"),
        ("kdenlive:id",                   str(kd_id)),
        ("kdenlive:control_uuid",         control_uuid),
        ("mute_on_pause",                 "0"),
        ("kdenlive:clip_type",            "0"),
        ("kdenlive:folderid",            "-1"),
        ("kdenlive:file_size",            str(file_size)),
        ("kdenlive:record_start_frame",   "-1"),
        ("kdenlive:record_start_frame_1", "-1"),
        ("kdenlive:kextractor",           "1"),
    ):
        _kd_prop(el, name, val)


def _kd_text_filter(
    parent: ET.Element, fid: str, *, service: str, props: list[tuple[str, str]],
    disabled: bool = False,
) -> None:
    f = ET.SubElement(parent, "filter", {"id": fid})
    for name, val in props:
        _kd_prop(f, name, val)
    _kd_prop(f, "mlt_service", service)
    _kd_prop(f, "kdenlive_id", service)
    _kd_prop(f, "kdenlive:collapsed", "0")
    if disabled:
        _kd_prop(f, "disable", "1")


def build_kdenlive(
    videos: list[dict],
    png_path: Path,
    fps_override: float | None = None,
    text_dur: float = 4.0,
    tip_max_dur: float = 4.0,
    event_delay: float = 7.0,
    info: dict | None = None,
) -> ET.Element:
    """
    Tracks (bottom to top):
        A1  audio of the clips
        V1  video clips (gaps between recordings preserved)
        V2  "Tips"    tip overlays            (top left)
        V3  "Status"  goal / show overlays    (top right, below the tips band)
        V4  "Info"    title + running timer   (only when `info` is given)
    """
    from math import gcd

    tl = compute_timeline(videos, fps_override, text_dur, tip_max_dur, event_delay)
    fps, width, height, frame = tl["fps"], tl["width"], tl["height"], tl["frame"]
    clip_layout    = tl["clip_layout"]
    total_dur      = tl["total_dur"]
    tip_markers    = tl["tip_markers"]
    status_markers = tl["status_markers"]
    all_markers    = tl["all_markers"]

    if any(dur is None for _, dur in clip_layout):
        print("Error: Kdenlive output needs a known duration for every clip "
              "(ffprobe failed on at least one file).", file=sys.stderr)
        sys.exit(1)

    sx = width / KD_REF_WIDTH

    def sc(v: float) -> int:
        return int(round(v * sx))

    def fr(seconds: float) -> int:
        return int(round(seconds * fps))

    _ids: dict[str, int] = {}

    def nid(prefix: str) -> str:
        n = _ids.get(prefix, 0)
        _ids[prefix] = n + 1
        return f"{prefix}{n}"

    def new_uuid() -> str:
        return "{" + str(uuid.uuid4()) + "}"

    out_dir  = png_path.parent.resolve()
    seq_uuid = new_uuid()
    seq_id   = 3
    img_id   = 4 + len(videos)
    img_uuid = new_uuid()
    last_out = t(total_dur - frame) if total_dur else t(0)

    mlt = ET.Element("mlt", {
        "LC_NUMERIC": "C",
        "producer":   "main_bin",
        "root":       str(out_dir),
        "version":    "7.43.0",
    })
    g = gcd(width, height)
    frac = Fraction(fps).limit_denominator(1001)
    ET.SubElement(mlt, "profile", {
        "colorspace":         "709",
        "description":        f"{width}x{height} {fps:.5g}fps",
        "display_aspect_den": str(height // g),
        "display_aspect_num": str(width  // g),
        "frame_rate_den":     str(frac.denominator),
        "frame_rate_num":     str(frac.numerator),
        "height":             str(height),
        "progressive":        "1",
        "sample_aspect_den":  "1",
        "sample_aspect_num":  "1",
        "width":              str(width),
    })

    # ── bin clips (one per recording) ─────────────────────────────────────────
    clips: list[dict] = []
    for i, vid in enumerate(videos):
        dur = clip_layout[i][1]
        c = {
            "kd_id":  4 + i,
            "uuid":   new_uuid(),
            "length": max(1, fr(dur)),
            "out":    t(dur - frame),
            "size":   vid["path"].stat().st_size if vid["path"].exists() else 0,
            "path":   vid["path"].resolve(),
        }
        c["chain"] = nid("chain")
        el = ET.SubElement(mlt, "chain", {"id": c["chain"], "out": c["out"]})
        _kd_video_props(el, c["path"], c["length"], c["kd_id"], c["uuid"], c["size"])
        clips.append(c)

    # ── black background (track 0 of the sequence) ────────────────────────────
    black_id = nid("producer")
    black = ET.SubElement(mlt, "producer", {"id": black_id, "in": t(0), "out": last_out})
    for name, val in (
        ("length", "2147483647"), ("eof", "continue"), ("resource", "black"),
        ("aspect_ratio", "1"), ("mlt_service", "color"),
        ("kdenlive:playlistid", "black_track"), ("mlt_image_format", "rgba"),
        ("set.test_audio", "0"),
    ):
        _kd_prop(black, name, val)

    # ── generic track builders ────────────────────────────────────────────────
    def add_playlist(audio: bool) -> tuple[str, ET.Element]:
        pid = nid("playlist")
        pl = ET.SubElement(mlt, "playlist", {"id": pid})
        if audio:
            _kd_prop(pl, "kdenlive:audio_track", "1")
        return pid, pl

    def add_track(audio: bool, fill, name: str | None = None) -> str:
        main_id, main_pl = add_playlist(audio)
        fill(main_pl)
        second_id, _ = add_playlist(audio)
        tid = nid("tractor")
        tr = ET.SubElement(mlt, "tractor", {"id": tid, "in": t(0), "out": last_out})
        if audio:
            _kd_prop(tr, "kdenlive:audio_track", "1")
        if name:
            _kd_prop(tr, "kdenlive:track_name", name)
        _kd_prop(tr, "kdenlive:trackheight", "75")
        _kd_prop(tr, "kdenlive:timeline_active", "1")
        _kd_prop(tr, "kdenlive:collapsed", "0")
        _kd_prop(tr, "kdenlive:thumbs_format")
        _kd_prop(tr, "kdenlive:audio_rec")
        hide = "video" if audio else "audio"
        for pid in (main_id, second_id):
            ET.SubElement(tr, "track", {"hide": hide, "producer": pid})
        if audio:
            for svc, extra in (
                ("volume",     [("window", "75"), ("max_gain", "20dB"), ("channel_mask", "-1")]),
                ("panner",     [("channel", "-1"), ("start", "0.5")]),
                ("audiolevel", [("iec_scale", "0"), ("dbpeak", "1")]),
            ):
                f = ET.SubElement(tr, "filter", {"id": nid("filter")})
                for n_, v_ in extra:
                    _kd_prop(f, n_, v_)
                _kd_prop(f, "mlt_service", svc)
                _kd_prop(f, "internal_added", "237")
                _kd_prop(f, "disable", "1")
        return tid

    def clip_copy_chains(test_audio: str, test_image: str) -> list[str]:
        ids = []
        for c in clips:
            cid = nid("chain")
            el = ET.SubElement(mlt, "chain", {"id": cid, "out": c["out"]})
            _kd_video_props(el, c["path"], c["length"], c["kd_id"], c["uuid"], c["size"])
            _kd_prop(el, "xml", "was here")
            _kd_prop(el, "set.test_audio", test_audio)
            _kd_prop(el, "set.test_image", test_image)
            ids.append(cid)
        return ids

    def clip_entries(chain_ids: list[str]):
        def fill(pl: ET.Element) -> None:
            cursor = 0.0
            for i, c in enumerate(clips):
                tl_start, dur = clip_layout[i]
                gap = tl_start - cursor
                if gap > frame / 2:
                    ET.SubElement(pl, "blank", {"length": t(gap)})
                e = ET.SubElement(pl, "entry", {"in": t(0), "out": c["out"], "producer": chain_ids[i]})
                _kd_prop(e, "kdenlive:id", str(c["kd_id"]))
                cursor = tl_start + dur
        return fill

    track_ids: list[str] = []

    # A1 (audio) then V1 (video) — the same recordings, split like Kdenlive's AV split
    track_ids.append(add_track(True,  clip_entries(clip_copy_chains("0", "1"))))
    track_ids.append(add_track(False, clip_entries(clip_copy_chains("1", "0"))))

    # ── transparent image clip that carries every text overlay ────────────────
    img_len = INFO_SEGMENT_MAX_SECONDS
    _write_transparent_png(png_path, width, height)
    img_pid = nid("producer")
    img = ET.SubElement(mlt, "producer", {"id": img_pid, "in": t(0), "out": t(img_len - frame)})
    for name, val in (
        ("length", t(img_len)), ("eof", "pause"), ("resource", str(png_path.resolve())),
        ("ttl", "25"), ("aspect_ratio", "1"), ("seekable", "1"), ("format", "2"),
        ("mlt_service", "qimage"), ("kdenlive:duration", t(5.0)), ("xml", "was here"),
        ("kdenlive:id", str(img_id)), ("kdenlive:control_uuid", img_uuid),
        ("kdenlive:clip_type", "2"), ("kdenlive:folderid", "5"),
        ("kdenlive:file_size", str(png_path.stat().st_size)),
        ("kdenlive:kextractor", "1"), ("kdenlive:monitorPosition", "0"),
    ):
        _kd_prop(img, name, val)

    def text_entry(pl: ET.Element, dur: float) -> ET.Element:
        e = ET.SubElement(pl, "entry", {"in": t(0), "out": t(dur - frame), "producer": img_pid})
        _kd_prop(e, "kdenlive:id", str(img_id))
        return e

    def stacked_starts(markers: list[dict]) -> list[float]:
        starts, end = [], 0.0
        for m in markers:
            s = max(m["time"], end)
            starts.append(s)
            end = s + m["dur"]
        return starts

    def overlay_fill(markers: list[dict], halign: str, y: int, band_h: int):
        markers = sorted(markers, key=lambda m: m["time"])
        starts = stacked_starts(markers)

        def fill(pl: ET.Element) -> None:
            cursor = 0.0
            for m, st in zip(markers, starts):
                gap = st - cursor
                if gap > frame / 2:
                    ET.SubElement(pl, "blank", {"length": t(gap)})
                e = text_entry(pl, m["dur"])
                _kd_text_filter(
                    e, nid("filter"), service="dynamictext",
                    props=[
                        ("argument",      m["label"]),
                        ("geometry",      f"0=0 {y} {width} {band_h} 1.000000"),
                        ("family",        KD_FONT),
                        ("size",          str(sc(50))),
                        ("weight",        "400"),
                        ("style",         "normal"),
                        ("fgcolour",      "0=0xffffffff"),
                        ("bgcolour",      "0=0x00000000"),
                        ("olcolour",      "0=0x000000ff"),
                        ("pad",           str(sc(10))),
                        ("halign",        halign),
                        ("valign",        "top"),
                        ("outline",       "3"),
                        ("underline",     "0"),
                        ("strikethrough", "0"),
                        ("opacity",       "1"),
                    ],
                )
                cursor = st + m["dur"]
        return fill

    band = sc(105)    # height of one text band (matches the 70 px @720p Shotcut bands)
    track_ids.append(add_track(False, overlay_fill(tip_markers,    "left",  0,    band), "Tips"))
    track_ids.append(add_track(False, overlay_fill(status_markers, "right", band, band), "Status"))

    # ── info track: title (fades out) + running timer, split into <=4h segments ─
    if info is not None:
        seg_len = float(info.get("seg_max", INFO_SEGMENT_MAX_SECONDS))
        n_seg   = max(1, int(_math.ceil(total_dur / seg_len))) if total_dur > 0 else 1
        hold_f  = fr(info["hold"])
        end_f   = fr(info["hold"] + info["fade"])
        full    = f"0 0 {width} {height}"

        def info_fill(pl: ET.Element) -> None:
            for si in range(n_seg):
                seg_start = si * seg_len
                this_len  = min(seg_len, total_dur - seg_start) if total_dur > 0 else seg_len
                e = text_entry(pl, this_len)
                _kd_text_filter(
                    e, nid("filter"), service="timer",
                    props=[
                        ("format",        "HH:MM:SS"),
                        ("start",         ""),
                        ("duration",      ""),
                        ("offset",        t(info["clock_start"] + seg_start)),
                        ("speed",         "1"),
                        ("direction",     "up"),
                        ("geometry",      f"0={full} 1.000000"),
                        ("family",        KD_FONT),
                        ("size",          str(sc(60))),
                        ("weight",        "400"),
                        ("style",         "normal"),
                        ("fgcolour",      "0=0xffffffff"),
                        ("bgcolour",      "0=0x00000000"),
                        ("olcolour",      "0=0x000000ff"),
                        ("pad",           "2"),
                        ("halign",        "right"),
                        ("valign",        "bottom"),
                        ("outline",       "3"),
                        ("underline",     "0"),
                        ("strikethrough", "0"),
                        ("opacity",       "1"),
                    ],
                )
                # Title: present on every segment (as in the sample) but only enabled on the first.
                _kd_text_filter(
                    e, nid("filter"), service="dynamictext", disabled=(si > 0),
                    props=[
                        ("argument",      f"{info['model']} - {info['date']}"),
                        ("geometry",      f"0={full} 1.000000;{hold_f}={full} 1.000000;{end_f}={full} 0.000000"),
                        ("family",        KD_FONT),
                        ("size",          str(sc(80))),
                        ("weight",        "400"),
                        ("style",         "normal"),
                        ("fgcolour",      f"0=0xffffffff;{hold_f}=0xffffffff;{end_f}=0xffffff00"),
                        ("bgcolour",      f"0=0x00000000;{hold_f}=0x00000000;{end_f}=0x00000000"),
                        ("olcolour",      f"0=0x000000ff;{hold_f}=0x000000ff;{end_f}=0x00000000"),
                        ("pad",           "0"),
                        ("halign",        "left"),
                        ("valign",        "bottom"),
                        ("outline",       str(max(1, sc(5)))),
                        ("underline",     "0"),
                        ("strikethrough", "0"),
                        ("opacity",       "1"),
                    ],
                )

        track_ids.append(add_track(False, info_fill, "Info"))

    # ── guides (timeline markers) ─────────────────────────────────────────────
    guides = [
        {
            "comment":  m["label"],
            "duration": 0,
            "pos":      fr(m["time"]),
            "type":     KD_GUIDE_TYPE.get(m["colour"], 0),
        }
        for m in all_markers
    ]
    guides_json = json.dumps(guides, indent=4, sort_keys=True) + "\n"

    # AV-split groups tie each clip's audio and video together (track index excludes black)
    groups = [
        {
            "children": [
                {"data": f"1:{fr(clip_layout[i][0])}:-1", "leaf": "clip", "type": "Leaf"},
                {"data": f"0:{fr(clip_layout[i][0])}:-1", "leaf": "clip", "type": "Leaf"},
            ],
            "type": "AVSplit",
        }
        for i in range(len(clips))
    ]
    groups_json = json.dumps(groups, indent=4, sort_keys=True) + "\n"

    # ── sequence tractor ──────────────────────────────────────────────────────
    seq_tid = nid("tractor")
    seq = ET.SubElement(mlt, "tractor", {"id": seq_tid, "in": t(0), "out": last_out})
    n_tracks = len(track_ids)
    for name, val in (
        ("kdenlive:duration",   t(total_dur)),
        ("kdenlive:maxduration", str(fr(total_dur))),
        ("kdenlive:clipname",   "Sequence 1"),
        ("kdenlive:description", ""),
        ("kdenlive:uuid",       seq_uuid),
        ("kdenlive:producer_type", "17"),
        ("kdenlive:control_uuid", seq_uuid),
        ("kdenlive:id",         str(seq_id)),
        ("kdenlive:clip_type",  "0"),
        ("kdenlive:folderid",   "2"),
        ("kdenlive:sequenceproperties.activeTrack",   str(n_tracks - 1)),
        ("kdenlive:sequenceproperties.audioTarget",   "0"),
        ("kdenlive:sequenceproperties.disablepreview", "0"),
        ("kdenlive:sequenceproperties.documentuuid",  seq_uuid),
        ("kdenlive:sequenceproperties.hasAudio",      "1"),
        ("kdenlive:sequenceproperties.hasVideo",      "1"),
        ("kdenlive:sequenceproperties.position",      "0"),
        ("kdenlive:sequenceproperties.scrollPos",     "0"),
        ("kdenlive:sequenceproperties.tracks",        str(n_tracks - 1)),
        ("kdenlive:sequenceproperties.tracksCount",   str(n_tracks)),
        ("kdenlive:sequenceproperties.verticalzoom",  "1"),
        ("kdenlive:sequenceproperties.videoTarget",   "1"),
        ("kdenlive:sequenceproperties.zonein",        "0"),
        ("kdenlive:sequenceproperties.zoneout",       "75"),
        ("kdenlive:sequenceproperties.zoom",          "8"),
        ("kdenlive:sequenceproperties.groups",        groups_json),
        ("kdenlive:sequenceproperties.guides",        guides_json),
        ("kdenlive:markers",                          guides_json),
    ):
        _kd_prop(seq, name, val)

    ET.SubElement(seq, "track", {"producer": black_id})
    for tid in track_ids:
        ET.SubElement(seq, "track", {"producer": tid})

    # audio mix: black(0) -> A1(1); video: black(0) -> each video track (2..n)
    mix = ET.SubElement(seq, "transition", {"id": nid("transition")})
    for name, val in (
        ("a_track", "0"), ("b_track", "1"), ("duck_threshold", "0"),
        ("duck_attenuation", "-12"), ("duck_level", "0"), ("duck_fade_in", "1500"),
        ("duck_fade_out", "250"), ("prefix", ""), ("mlt_service", "mix"),
        ("kdenlive_id", "mix"), ("internal_added", "237"), ("always_active", "1"),
        ("accepts_blanks", "1"), ("sum", "1"),
    ):
        _kd_prop(mix, name, val)
    for b_track in range(2, n_tracks + 1):
        qb = ET.SubElement(seq, "transition", {"id": nid("transition")})
        for name, val in (
            ("a_track", "0"), ("b_track", str(b_track)), ("compositing", "0"),
            ("distort", "0"), ("rotate_center", "0"), ("mlt_service", "qtblend"),
            ("kdenlive_id", "qtblend"), ("internal_added", "237"), ("always_active", "1"),
        ):
            _kd_prop(qb, name, val)
    for svc, extra in (
        ("volume", [("window", "75"), ("max_gain", "20dB"), ("channel_mask", "-1")]),
        ("panner", [("channel", "-1"), ("start", "0.5")]),
    ):
        f = ET.SubElement(seq, "filter", {"id": nid("filter")})
        for n_, v_ in extra:
            _kd_prop(f, n_, v_)
        _kd_prop(f, "mlt_service", svc)
        _kd_prop(f, "internal_added", "237")
        _kd_prop(f, "disable", "1")

    # ── main bin ──────────────────────────────────────────────────────────────
    mb = ET.SubElement(mlt, "playlist", {"id": "main_bin"})
    for name, val in (
        ("kdenlive:folder.-1.2", "Sequences"),
        ("kdenlive:sequenceFolder", "2"),
        ("kdenlive:folder.-1.5", "Pasted clips"),
        ("kdenlive:docproperties.activetimeline", seq_uuid),
        ("kdenlive:docproperties.audioChannels", "2"),
        ("kdenlive:docproperties.binsort", "0"),
        ("kdenlive:docproperties.browserurl", str(out_dir) + "/"),
        ("kdenlive:docproperties.documentid", str(int(time.time() * 1000))),
        ("kdenlive:docproperties.enableTimelineZone", "0"),
        ("kdenlive:docproperties.enableexternalproxy", "0"),
        ("kdenlive:docproperties.enableproxy", "0"),
        ("kdenlive:docproperties.externalproxyparams", "./;;.LRV;./;;.MP4"),
        ("kdenlive:docproperties.generateimageproxy", "0"),
        ("kdenlive:docproperties.generateproxy", "0"),
        ("kdenlive:docproperties.guidesCategories", json.dumps(KD_GUIDE_CATEGORIES, indent=4) + "\n"),
        ("kdenlive:docproperties.kdenliveversion", KD_VERSION),
        ("kdenlive:docproperties.opensequences", seq_uuid),
        ("kdenlive:docproperties.patchversion", "1"),
        ("kdenlive:docproperties.previewextension", ""),
        ("kdenlive:docproperties.previewparameters", ""),
        ("kdenlive:docproperties.profile", _kd_profile_name(width, height, fps)),
        ("kdenlive:docproperties.proxyextension", ""),
        ("kdenlive:docproperties.proxyimageminsize", "2000"),
        ("kdenlive:docproperties.proxyimagesize", "800"),
        ("kdenlive:docproperties.proxyminsize", "1000"),
        ("kdenlive:docproperties.proxyparams", ""),
        ("kdenlive:docproperties.proxyresize", "640"),
        ("kdenlive:docproperties.seekOffset", "30000"),
        ("kdenlive:docproperties.sessionid", new_uuid()),
        ("kdenlive:docproperties.uuid", seq_uuid),
        ("kdenlive:docproperties.version", "1.1"),
        ("kdenlive:expandedFolders", ""),
        ("kdenlive:binZoom", "4"),
        ("kdenlive:extraBins", "project_bin:-1:0"),
        ("kdenlive:documentnotes", ""),
        ("kdenlive:documentnotesversion", "2"),
        ("xml_retain", "1"),
    ):
        _kd_prop(mb, name, val)
    for c in clips:
        ET.SubElement(mb, "entry", {"in": t(0), "out": c["out"], "producer": c["chain"]})
    ET.SubElement(mb, "entry", {"in": t(0), "out": t(0), "producer": seq_tid})
    ET.SubElement(mb, "entry", {"in": t(0), "out": t(img_len - frame), "producer": img_pid})

    # ── project tractor ───────────────────────────────────────────────────────
    proj = ET.SubElement(mlt, "tractor", {"id": nid("tractor"), "in": t(0), "out": last_out})
    _kd_prop(proj, "kdenlive:projectTractor", "1")
    ET.SubElement(proj, "track", {"in": t(0), "out": last_out, "producer": seq_tid})

    return mlt


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main() -> None:
    parser = argparse.ArgumentParser(
        description="Build a Shotcut (.mlt) or Kdenlive (.kdenlive) project from stream recordings + .event files.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("directory", nargs="?", default=".", help="Directory containing .mp4 + .mp4.event files")
    parser.add_argument("--output", "-o", default=None, help="Output project path")
    parser.add_argument(
        "--format", choices=("shotcut", "kdenlive"), default="shotcut", dest="fmt",
        help="Project format to write (default: shotcut). kdenlive also writes a small "
             "transparent PNG next to the project to carry the text overlays.",
    )
    parser.add_argument("--fps", type=float, default=None, help="Override timeline fps")
    parser.add_argument("--text-duration", type=float, default=4.0, dest="text_dur", help="Seconds text is visible")
    parser.add_argument("--tip-max-duration", type=float, default=4.0, dest="tip_max_dur", help="Max seconds tip text is visible")
    parser.add_argument("--tz-offset", type=float, default=-5.0, dest="tz_offset", help="Hours to add to filename to derive UTC")
    parser.add_argument(
        "--event-delay", type=float, default=7.0, dest="event_delay",
        help="Seconds to delay all events to account for live stream lag (default: 7.0)",
    )
    parser.add_argument(
        "--model-name", default=None, dest="model_name",
        help="Name shown in the lower-left title (default: room name from the first filename)",
    )
    parser.add_argument(
        "--no-info-overlay", action="store_true", dest="no_info",
        help="Skip the V4 title + timer layer",
    )
    parser.add_argument(
        "--title-hold", type=float, default=8.0, dest="title_hold",
        help="Seconds the lower-left title stays fully visible (default: 8)",
    )
    parser.add_argument(
        "--title-fade", type=float, default=2.0, dest="title_fade",
        help="Seconds the title takes to fade out after the hold (default: 2)",
    )
    parser.add_argument(
        "--overlay-max-hours", type=float, default=4.0, dest="overlay_max_hours",
        help="Maximum length of one timer segment in hours (Shotcut limit: 4)",
    )
    args = parser.parse_args()

    check_ffprobe()

    directory = Path(args.directory).resolve()
    if not directory.is_dir():
        print(f"Error: '{directory}' is not a directory.", file=sys.stderr)
        sys.exit(1)

    default_name = "output.kdenlive" if args.fmt == "kdenlive" else "output.mlt"
    output_path = Path(args.output) if args.output else directory / default_name
    tz_delta = timedelta(hours=args.tz_offset)

    mp4_files = sorted(directory.glob("*.mp4")) or sorted(directory.glob("*.MP4"))
    if not mp4_files:
        print("No .mp4 files found.", file=sys.stderr)
        sys.exit(1)

    videos = []
    for mp4 in mp4_files:
        fn_ts = parse_filename_ts(mp4.name)
        if fn_ts is None:
            continue

        print(f"  Probing  {mp4.name} \u2026", end=" ", flush=True)
        try:
            probe = probe_video(mp4)
            print(f"{probe['duration']:.1f}s  {probe['fps']:.5g}fps  {probe['width']}x{probe['height']}")
        except RuntimeError as exc:
            print(f"FAILED: {exc}")
            probe = None

        event_path = mp4.with_suffix(mp4.suffix + ".event")
        events = []
        if event_path.exists():
            events = load_events(event_path)
            gt = GoalTracker()
            n = sum(1 for e in events if describe_event(e, goal_tracker=gt))
            print(f"           {event_path.name}: {len(events)} events, {n} markers")

        utc_start = first_event_utc(events) or (fn_ts + tz_delta)
        tz_start = fn_ts + tz_delta

        videos.append({
            "path":      mp4,
            "fn_ts":     fn_ts,
            "start_dt":  utc_start,
            "tz_start":  tz_start,
            "events":    events,
            "probe":     probe,
        })

    if not videos:
        print("No valid video files found.", file=sys.stderr)
        sys.exit(1)

    videos.sort(key=lambda v: v["fn_ts"])

    info = None
    if not args.no_info:
        first = videos[0]
        fn = first["fn_ts"]    # filename clock time (local), as written in the name
        info = {
            "model":       args.model_name or parse_filename_room(first["path"].name) or "",
            "date":        fn.strftime("%Y/%m/%d"),
            "clock_start": fn.hour * 3600 + fn.minute * 60 + fn.second,
            "hold":        args.title_hold,
            "fade":        args.title_fade,
            "seg_max":     min(args.overlay_max_hours, 4.0) * 3600,
        }

    if args.fmt == "kdenlive":
        probe_dims = max(
            (v["probe"] for v in videos if v.get("probe")),
            key=lambda p: int(p.get("width", 0)) * int(p.get("height", 0)),
            default={"width": 1280, "height": 720},
        )
        png_path = output_path.with_name(
            f"transparent_{probe_dims['width']}x{probe_dims['height']}.png"
        )
        mlt_tree = build_kdenlive(
            videos,
            png_path,
            fps_override=args.fps,
            text_dur=args.text_dur,
            tip_max_dur=args.tip_max_dur,
            event_delay=args.event_delay,
            info=info,
        )
        print(f"  Wrote overlay carrier image: {png_path}")
    else:
        mlt_tree = build_mlt(
            videos,
            fps_override=args.fps,
            text_dur=args.text_dur,
            tip_max_dur=args.tip_max_dur,
            event_delay=args.event_delay,
            info=info,
        )
    ET.indent(mlt_tree, space=" " if args.fmt == "kdenlive" else "  ")
    ET.ElementTree(mlt_tree).write(str(output_path), encoding="utf-8", xml_declaration=True)
    print(f"Done \u2192 {output_path}")


if __name__ == "__main__":
    main()
