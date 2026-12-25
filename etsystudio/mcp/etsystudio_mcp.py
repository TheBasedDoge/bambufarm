"""Thumbnail Generator MCP server.

Lets Claude make Etsy/eBay thumbnails, shop banners and custom-size images from photos on this
computer. Rendering is done by thumbnail_creator.html itself, loaded in a hidden browser (Edge by
default), so files come out identical to exporting from the app.

Run by an MCP client (e.g. Claude Desktop) over stdio:  python etsystudio_mcp.py
Part of BambuFarm: the app is the one the farm's Thumbnails tab serves, and by default the presets are the ones
saved in that tab (kept on the farm PC).

Settings (all optional, environment variables):
  ETSYSTUDIO_APP       path to thumbnail_creator.html      (default: the farm repo's
                       bambu/src/main/resources/etsystudio/thumbnail_creator.html)
  ETSYSTUDIO_PRESETS   saved presets: the farm's <data>/etsystudio/kv/etsy_studio_presets_v1.txt or an
                       thumbnail-presets.json exported from the app (default: the farm's, found through the
                       repo's prod-path.txt, else thumbnail-presets.json next to the app)
  ETSYSTUDIO_FARM_DATA the farm's data folder, if prod-path.txt can't find it
  ETSYSTUDIO_OUTPUT    folder for finished images          (default: a "thumbnails" folder beside each photo)
  ETSYSTUDIO_BROWSER   msedge | chrome | chromium          (default: try msedge, then chrome, then Playwright's chromium)
  ETSYSTUDIO_PROFILE   browser profile folder; caches fonts and the background-removal model
"""
from __future__ import annotations

import asyncio
import base64
import json
import os
import sys
import tempfile
from contextlib import asynccontextmanager
from datetime import datetime
from pathlib import Path
from typing import Any, Literal

from pydantic import BaseModel, Field
from mcp.server.mcpserver import Image, MCPServer
from mcp.server.mcpserver.exceptions import ToolError   # message reaches Claude (a plain exception is hidden)
from playwright.async_api import async_playwright

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent          # BambuFarm_Project
_BUNDLED = REPO / "bambu" / "src" / "main" / "resources" / "etsystudio" / "thumbnail_creator.html"
APP = Path(os.environ.get("ETSYSTUDIO_APP", _BUNDLED if _BUNDLED.exists() else HERE.parent / "thumbnail_creator.html")).expanduser()


def _farm_presets() -> Path | None:
    """The presets saved in the farm's Thumbnails tab: <data>/etsystudio/kv/etsy_studio_presets_v1.txt."""
    data = os.environ.get("ETSYSTUDIO_FARM_DATA")
    if not data:
        try:   # the deploy scripts' record of the live folder, e.g. C:\Bambu-Farm-Data\bambu-liveview
            data = str(Path((REPO / "prod-path.txt").read_text(encoding="utf-8").strip()) / "data")
        except OSError:
            return None
    f = Path(data).expanduser() / "etsystudio" / "kv" / "etsy_studio_presets_v1.txt"
    return f if f.exists() else None


def _exported_presets() -> Path:
    """Presets exported from the app, next to it. Older versions named the file etsystudio-presets.json."""
    new, old = APP.parent / "thumbnail-presets.json", APP.parent / "etsystudio-presets.json"
    return old if old.exists() and not new.exists() else new


PRESETS_FILE = Path(os.environ.get("ETSYSTUDIO_PRESETS") or _farm_presets()
                    or _exported_presets()).expanduser()
OUTPUT = os.environ.get("ETSYSTUDIO_OUTPUT")
_base = Path(os.environ.get("LOCALAPPDATA") or Path.home() / ".cache")
PROFILE = Path(os.environ.get("ETSYSTUDIO_PROFILE", _base / "EtsyStudioMCP" / "browser")).expanduser()
PHOTO_TYPES = {".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".webp": "image/webp"}


def log(*a: Any) -> None:
    print("[thumbnail-generator]", *a, file=sys.stderr, flush=True)   # stdout carries the MCP protocol


# ─────────────────────────── renderer: one hidden browser page, one render at a time ───────────────────────────
class Renderer:
    def __init__(self) -> None:
        self._pw = self._ctx = self._page = None
        self._lock = asyncio.Lock()
        self._app_time = 0.0
        self.browser_name = ""

    async def _start(self) -> None:
        if not APP.exists():
            raise ToolError(f"Can't find the app at {APP}. Set ETSYSTUDIO_APP to thumbnail_creator.html.")
        self._pw = await async_playwright().start()
        wanted = os.environ.get("ETSYSTUDIO_BROWSER")
        channels = [wanted] if wanted else ["msedge", "chrome", "chromium"]
        PROFILE.mkdir(parents=True, exist_ok=True)
        errors = []
        for ch in channels:
            kw = {} if ch == "chromium" else {"channel": ch}
            # the second try uses a throwaway profile, for when another Claude window already has PROFILE open
            for profile in (str(PROFILE), None):
                try:
                    self._ctx = await self._pw.chromium.launch_persistent_context(
                        profile or tempfile.mkdtemp(prefix="etsystudio_"), headless=True,
                        viewport={"width": 1400, "height": 900}, **kw)
                    self.browser_name = ch
                    break
                except Exception as e:  # not installed, or the profile is in use
                    errors.append(f"{ch}: {str(e).splitlines()[0]}")
            if self._ctx:
                break
        if not self._ctx:
            raise ToolError("No browser could be started (" + "; ".join(errors) +
                               "). Install Edge or Chrome, or run: python -m playwright install chromium")
        self._page = self._ctx.pages[0] if self._ctx.pages else await self._ctx.new_page()
        self._page.on("pageerror", lambda e: log("page error:", e))
        await self._load_app()
        log(f"renderer ready ({self.browser_name}, {APP.name})")

    async def _load_app(self) -> None:
        self._app_time = APP.stat().st_mtime
        await self._page.goto(APP.as_uri())
        try:
            await self._page.wait_for_function("window.EtsyStudioAPI && window.EtsyStudioAPI.version >= 2", timeout=30000)
        except Exception:
            raise ToolError(f"{APP} is too old for this MCP server; use the thumbnail_creator.html that came with it.") from None

    async def call(self, script: str, arg: Any = None) -> Any:
        async with self._lock:
            if self._page is None or self._page.is_closed():
                await self.close()
                await self._start()
            elif APP.stat().st_mtime != self._app_time:   # the app was updated since it was loaded
                await self._load_app()
            return await self._page.evaluate(script, arg)

    async def close(self) -> None:
        try:
            if self._ctx:
                await self._ctx.close()
            if self._pw:
                await self._pw.stop()
        except Exception:
            pass
        self._pw = self._ctx = self._page = None


renderer = Renderer()


@asynccontextmanager
async def lifespan(_server: MCPServer):
    try:
        yield {}
    finally:
        await renderer.close()


mcp = MCPServer(
    "thumbnail-generator",
    instructions=(
        "Makes finished listing images from product photos on this computer, using the "
        "Thumbnail Generator app and its presets (default: 'Default Look' — white title over a blue subtitle, "
        "top-left, thin black outline). The title is the product name; the subtitle is usually the "
        "variant, size, colour or what it fits, e.g. 'Blue, Large'. Long text shrinks automatically to stay inside "
        "Etsy's square, mobile (3:4) and search (4:3) crops and eBay's square one; results report the fitted size and whether "
        "any crop still cuts text off. Look at the returned preview before telling the user it's done. "
        "For one photo that covers several variants, use make_thumbnails with `versions`: one file per version. "
        "Use list_photos to find photos and list_presets for the available looks."
    ),
    lifespan=lifespan,
)


# ─────────────────────────── helpers ───────────────────────────
class Callout(BaseModel):
    """An arrow with a label pointing at a feature. Positions are fractions of the image (0 = left/top, 1 = right/bottom)."""
    text: str = Field(description="Short label, e.g. 'Bolts to OEM holes'")
    x: float = Field(ge=0, le=1, description="Dot position across the image (0–1)")
    y: float = Field(ge=0, le=1, description="Dot position down the image (0–1)")
    label_x: float = Field(ge=0, le=1, description="Label centre across the image (0–1); put it in open space")
    label_y: float = Field(ge=0, le=1, description="Label centre down the image (0–1)")


def _saved_presets() -> list[dict]:
    if not PRESETS_FILE.exists():
        return []
    try:
        j = json.loads(PRESETS_FILE.read_text(encoding="utf-8"))
        items = j if isinstance(j, list) else j.get("presets", [])
        return [p for p in items if isinstance(p, dict) and isinstance(p.get("name"), str) and isinstance(p.get("data"), dict)]
    except Exception as e:
        log(f"couldn't read {PRESETS_FILE}: {e}")
        return []


def _photo(path: str) -> Path:
    p = Path(path).expanduser()
    if not p.is_file():
        raise ToolError(f"Photo not found: {p}")
    if p.suffix.lower() not in PHOTO_TYPES:
        raise ToolError(f"{p.name} isn't a JPG, PNG or WEBP photo")
    return p


def _out_dir(photo: Path, output_folder: str | None) -> Path:
    d = Path(output_folder).expanduser() if output_folder else Path(OUTPUT).expanduser() if OUTPUT else photo.parent / "thumbnails"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _crop_line(clipped: dict | None) -> str:
    if not clipped:
        return ""
    names = {"square": "Etsy square", "portrait": "Etsy mobile 3:4", "landscape": "Etsy search 4:3", "ebay": "eBay square"}
    bad = [names[k] for k, v in clipped.items() if v]
    return "Etsy and eBay crops: all clear." if not bad else f"⚠ Crops cut off text in: {', '.join(bad)}. Shorten the text, lower the size or move it."


async def _render(kind: Literal["thumb", "banner", "custom"], photo: str, title: str, subtitle: str, preset: str,
                  output_folder: str | None, file_name: str | None, remove_background: bool, zoom: float,
                  shift_x: float, shift_y: float, callouts: list[Callout] | None, settings: dict[str, Any] | None,
                  fmt: str = "jpg", used: set[str] | None = None, by_version: bool = False, **extra: Any) -> tuple[str, bytes]:
    """Render and save one image. used: files already written in this batch, so none is overwritten by another."""
    p = _photo(photo)
    data_url = f"data:{PHOTO_TYPES[p.suffix.lower()]};base64," + base64.b64encode(p.read_bytes()).decode()
    opts = {"image": data_url, "mode": kind, "title": title, "subtitle": subtitle, "preset": preset or None,
            "presets": _saved_presets(), "removeBackground": remove_background, "zoom": zoom,
            "shiftX": shift_x, "shiftY": shift_y, "settings": settings or {}, "format": fmt,
            "callouts": [{"text": c.text, "x": c.x, "y": c.y, "labelX": c.label_x, "labelY": c.label_y} for c in callouts] if callouts else None,
            **extra}
    try:
        r = await renderer.call("o => window.EtsyStudioAPI.render(o)", opts)
    except Exception as e:
        msg = str(e).split("\n")[0].replace("Page.evaluate: ", "").replace("Error: ", "")
        raise ToolError(msg) from None
    folder, base, tail = _out_dir(p, output_folder), (file_name or p.stem).strip(), f"{r['suffix']}.{r['ext']}"
    if by_version and subtitle.strip():
        base += f"_{r['slug']}"
    out = folder / (base + tail)
    if used is not None:
        if str(out).lower() in used and subtitle.strip() and not by_version:   # same photo twice: tell them apart by version
            base += f"_{r['slug']}"
            out = folder / (base + tail)
        n = 2
        while str(out).lower() in used:
            out, n = folder / f"{base}_{n}{tail}", n + 1
        used.add(str(out).lower())
    replaced = out.exists()
    out.write_bytes(base64.b64decode(r["data"]))
    sizes, fit = r["sizes"], r.get("fitted") or {}
    size_note = f"title {sizes['title']}" + (f" (auto-fit → {fit['title']})" if fit.get("title", sizes["title"]) < sizes["title"] - 0.5 else "")
    size_note += f", subtitle {sizes['subtitle']}" + (f" (auto-fit → {fit['subtitle']})" if fit.get("subtitle", sizes["subtitle"]) < sizes["subtitle"] - 0.5 else "")
    lines = [f"Saved {out} ({r['width']}×{r['height']} px, {r['bytes'] / 1e6:.1f} MB, style {r['style']}, {size_note}).",
             "(Replaced the earlier file of that name.)" if replaced else "",
             _crop_line(r.get("clipped")),
             "Background removed (fill white unless set)." if r.get("removedBackground") else ""]
    return "\n".join(x for x in lines if x), base64.b64decode(r["preview"])


COMMON = """
    photo: full path to a JPG/PNG/WEBP photo on this computer.
    title: product name (white, large). subtitle: variant line, such as size, colour or what it fits (accent colour). Either can be "".
    preset: a look from list_presets (built-ins plus the user's exported presets). Default "Default Look".
    output_folder: where to save; default a "thumbnails" folder beside the photo. file_name: base name
      without extension (default: the photo's name); a suffix like _thumbnail is added.
    remove_background: cut the product out (best for products shot on their own);
      the fill becomes white. The first use downloads an ~88 MB model, so it can take a minute.
    zoom: 0.5–3 (1 = photo fills the frame). shift_x / shift_y: move the photo, in % of the frame
      (+ = right / down); useful after zooming, or when zoomed out to make room for text.
    callouts: arrows with labels pointing at features (positions are 0–1 fractions of the image).
    settings: optional low-level overrides by key (see describe_settings), e.g. {"colorAcc": "#ef4444"}.
    format: "jpg" (default; usually under 1 MB, which Etsy recommends) or "png" (lossless, several MB).
    An existing file of the same name is replaced, so give a different file_name to keep both.
    preview: include a small JPEG preview in the reply (look at it before reporting success).
"""


_DOCS = {
    "make_thumbnail": "Make an Etsy/eBay listing thumbnail (2000 px wide) from a photo and save it. ratio: 1:1 "
                      "(default, 2000×2000), 5:4, 4:3 or 16:9. The reply says whether Etsy's or eBay's "
                      "crops cut off any text.",
    "make_banner": "Make an Etsy shop banner from a photo and save it. size: mini (2400×320, shop homepage), "
                   "big (2400×600, hero banner) or receipt (1140×150, order emails). Banners use their own label "
                   "style, text sizes and margins (bStyle, bSizeTop, bMarginX… in settings).",
    "make_custom_size": "Make an image at any size up to 8000×8000 px (e.g. 1080×1080 for Instagram, 1200×628 for a "
                        "Facebook link) with the same label styles, and save it.",
}


def _doc(name: str) -> str:   # tool description = what it makes + the shared parameter notes
    return _DOCS[name] + "\n" + COMMON


def _reply(text: str, preview: bytes, show: bool) -> list:
    return [text, Image(data=preview, format="jpeg")] if show else [text]


# ─────────────────────────── tools ───────────────────────────


@mcp.tool(structured_output=False, description=_doc("make_thumbnail"))
async def make_thumbnail(photo: str, title: str, subtitle: str = "", preset: str = "Default Look",
                         ratio: Literal["1:1", "5:4", "4:3", "16:9"] = "1:1", output_folder: str | None = None,
                         file_name: str | None = None, remove_background: bool = False, zoom: float = 1.0,
                         shift_x: float = 0, shift_y: float = 0, callouts: list[Callout] | None = None,
                         settings: dict[str, Any] | None = None, format: Literal["jpg", "png"] = "jpg", preview: bool = True) -> list:
    """Make an Etsy/eBay listing thumbnail (2000 px wide) from a photo and save it.
    ratio: 1:1 (default, 2000×2000), 5:4, 4:3 or 16:9. The reply says whether Etsy's or
    eBay's crops cut off any text."""
    text, pv = await _render("thumb", photo, title, subtitle, preset, output_folder, file_name, remove_background,
                             zoom, shift_x, shift_y, callouts, settings, fmt=format, ratio=ratio)
    return _reply(text, pv, preview)



@mcp.tool(structured_output=False, description=_doc("make_banner"))
async def make_banner(photo: str, title: str, subtitle: str = "", size: Literal["mini", "big", "receipt"] = "mini",
                      preset: str = "Default Look", output_folder: str | None = None, file_name: str | None = None,
                      remove_background: bool = False, zoom: float = 1.0, shift_x: float = 0, shift_y: float = 0,
                      settings: dict[str, Any] | None = None, format: Literal["jpg", "png"] = "jpg", preview: bool = True) -> list:
    """Make an Etsy shop banner from a photo and save it.
    size: mini (2400×320, shop homepage), big (2400×600, hero banner) or receipt (1140×150, order emails).
    Banners use their own label style, text sizes and margins (bStyle, bSizeTop, bMarginX… in settings)."""
    text, pv = await _render("banner", photo, title, subtitle, preset, output_folder, file_name, remove_background,
                             zoom, shift_x, shift_y, None, settings, fmt=format, bannerSize=size)
    return _reply(text, pv, preview)



@mcp.tool(structured_output=False, description=_doc("make_custom_size"))
async def make_custom_size(photo: str, width: int, height: int, title: str = "", subtitle: str = "",
                           preset: str = "Default Look", output_folder: str | None = None, file_name: str | None = None,
                           remove_background: bool = False, zoom: float = 1.0, shift_x: float = 0, shift_y: float = 0,
                           callouts: list[Callout] | None = None, settings: dict[str, Any] | None = None,
                           format: Literal["jpg", "png"] = "jpg", preview: bool = True) -> list:
    """Make an image at any size up to 8000×8000 px (e.g. 1080×1080 for Instagram, 1200×628 for a
    Facebook link) with the same label styles, and save it."""
    text, pv = await _render("custom", photo, title, subtitle, preset, output_folder, file_name, remove_background,
                             zoom, shift_x, shift_y, callouts, settings, fmt=format, width=width, height=height)
    return _reply(text, pv, preview)



class ThumbnailJob(BaseModel):
    photo: str = Field(description="Full path to the photo")
    title: str
    subtitle: str = ""
    versions: list[str] | None = Field(None, description="Make one file per version from this photo, each used as the subtitle, e.g. ["
                                       "'Blue, Small', 'Blue, Large']. Added to `subtitle` if that is set too.")
    file_name: str | None = None
    preset: str | None = Field(None, description="Overrides the batch preset for this photo")
    remove_background: bool = False
    zoom: float = 1.0
    shift_x: float = 0
    shift_y: float = 0
    callouts: list[Callout] | None = None


@mcp.tool(structured_output=False)
async def make_thumbnails(jobs: list[ThumbnailJob], preset: str = "Default Look",
                          ratio: Literal["1:1", "5:4", "4:3", "16:9"] = "1:1", output_folder: str | None = None,
                          format: Literal["jpg", "png"] = "jpg", previews: bool = True) -> list:
    """Make listing thumbnails for several photos, or several versions of one photo, in one go (same preset
    and ratio unless a job overrides the preset). For one product that comes in several versions, give the job
    `versions`: each becomes the subtitle of its own file, with the version in the file name. Files made in
    one call never overwrite each other. Returns one line per file with where it was saved and any crop
    warnings, plus small previews (up to 8). A failure on one photo doesn't stop the rest."""
    lines, images, used, total = [], [], set(), 0
    for j in jobs:
        fits = [f.strip() for f in (j.versions or []) if f.strip()]
        subs = list(dict.fromkeys(([j.subtitle] if j.subtitle.strip() else []) + fits)) if fits else [j.subtitle]
        for sub in subs:
            total += 1
            try:
                text, pv = await _render("thumb", j.photo, j.title, sub, j.preset or preset, output_folder,
                                         j.file_name, j.remove_background, j.zoom, j.shift_x, j.shift_y, j.callouts,
                                         None, fmt=format, used=used, by_version=bool(fits), ratio=ratio)
                lines.append(text.replace("\n", " "))
                if previews and len(images) < 8:
                    images.append(Image(data=pv, format="jpeg"))
            except Exception as e:
                lines.append(f"✗ {j.photo}{f' ({sub})' if fits else ''}: {e}")
    ok = sum(1 for l in lines if l.startswith("Saved"))
    return [f"{ok} of {total} thumbnails made.\n" + "\n".join(lines), *images]


@mcp.tool(structured_output=False)
async def list_presets() -> str:
    """List the looks that make_* tools accept as `preset`: the app's built-ins plus the presets saved in the
    farm's Thumbnails tab (or an thumbnail-presets.json exported from the app)."""
    items = await renderer.call("x => window.EtsyStudioAPI.listPresets(x)", _saved_presets())
    lines = [f"- {p['name']} ({'built-in' if p['builtin'] else 'saved'}; style {p['style'] or '?'}, font {p['font'] or '?'})" for p in items]
    note = "" if PRESETS_FILE.exists() else (f"\n(No saved presets at {PRESETS_FILE}. Save presets in the farm's Thumbnails tab, "
                                             "or set ETSYSTUDIO_PRESETS to an exported thumbnail-presets.json.)")
    return "Presets:\n" + "\n".join(lines) + note


@mcp.tool(structured_output=False)
async def list_photos(folder: str, recursive: bool = False) -> str:
    """List JPG/PNG/WEBP photos in a folder (newest first), to find what to make thumbnails from.
    Skips the "thumbnails" output folders."""
    d = Path(folder).expanduser()
    if not d.is_dir():
        raise ToolError(f"Not a folder: {d}")
    it = d.rglob("*") if recursive else d.iterdir()
    files = [f for f in it if f.is_file() and f.suffix.lower() in PHOTO_TYPES and "thumbnails" not in f.parts[len(d.parts):-1]]
    files.sort(key=lambda f: f.stat().st_mtime, reverse=True)
    if not files:
        return f"No photos in {d}."
    rows = [f"- {f}  ({f.stat().st_size / 1e6:.1f} MB, {datetime.fromtimestamp(f.stat().st_mtime):%Y-%m-%d})" for f in files[:200]]
    more = f"\n…and {len(files) - 200} more" if len(files) > 200 else ""
    return f"{len(files)} photo(s) in {d}:\n" + "\n".join(rows) + more


@mcp.tool(structured_output=False)
async def describe_settings() -> str:
    """Show every low-level setting key with its default value, for the `settings` override on make_*
    tools. Thumbnail/custom keys: style, sizeTop, sizeBot, marginX, marginY (%), voffset, colorAcc,
    colorTxt, bgColor, font, upperCase, autoFit, olTopOn/olTopW/olTopC (title outline), gradStr/gradHgt/
    gradMid/gradPos, imgBright/imgContrast/imgSat (photo adjust, %), calloutSize. Banner copies start with b."""
    d = await renderer.call("() => { const s = defaultSettings(); const keys = window.EtsyStudioAPI.settingKeys(); return Object.fromEntries(keys.map(k => [k, s[k]])); }")
    styles = "Styles: bar (Gradient Bar), topbar (Top Bar), badge, side, overlay, split, splitr, outline, classic (Classic Centered; '|' forces a line break), none."
    fonts = "Fonts: Barlow Condensed, Bebas Neue, Oswald, Rajdhani, Teko, Black Han Sans, Source Sans 3."
    return "Default settings:\n" + json.dumps(d, indent=1) + "\n" + styles + "\n" + fonts


def main() -> None:
    log(f"app: {APP}")
    mcp.run("stdio")


if __name__ == "__main__":
    main()
